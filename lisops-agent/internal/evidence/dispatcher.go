// Package evidence 提供类型化只读诊断，禁止任意命令、环境和文件浏览。
package evidence

import (
	"context"
	"encoding/json"
	"errors"
	"sync"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

// Authorization 是平台从可信会话签发的受限授权上下文，不接受探针自行扩大范围。
type Authorization struct {
	UserID             string `json:"userId"`
	HostID             string `json:"hostId"`
	Action             string `json:"action"`
	RecoveryGeneration string `json:"recoveryGeneration"`
	PermissionVersion  uint64 `json:"permissionVersion"`
	PolicyVersion      string `json:"policyVersion"`
}

// Parameters 只含两类证据明确批准的选项，其他操作字段会被严格解码拒绝。
type Parameters struct {
	Limit          int     `json:"limit"`
	SampleWindowMs *int    `json:"sampleWindowMs,omitempty"`
	SourceID       *string `json:"sourceId,omitempty"`
	Start          *string `json:"start,omitempty"`
	End            *string `json:"end,omitempty"`
}

// Request 绑定当前身份、代次和一次性关联，deadline 最长十秒。
type Request struct {
	HostID          string        `json:"hostId"`
	AgentID         string        `json:"agentId"`
	ConnectionEpoch uint64        `json:"connectionEpoch"`
	CorrelationID   string        `json:"correlationId"`
	EvidenceType    string        `json:"evidenceType"`
	Deadline        string        `json:"deadline"`
	Authorization   Authorization `json:"authorization"`
	Parameters      Parameters    `json:"parameters"`
}

// Response 在任何来源缺失时返回明确状态，不用空成功冒充真实证据。
type Response struct {
	EvidenceType string   `json:"evidenceType"`
	HostID       string   `json:"hostId"`
	Status       string   `json:"status"`
	Reason       string   `json:"reason"`
	CollectedAt  string   `json:"collectedAt"`
	Source       string   `json:"source"`
	Truncated    bool     `json:"truncated"`
	Quality      []string `json:"quality"`
	Content      any      `json:"content"`
}

// Binding 是本地持久身份与当前连接代次，远端负载不能覆盖。
type Binding struct {
	HostID, AgentID, RecoveryGeneration string
	Epoch                               uint64
}

// Dispatcher 独立限制主机和用户频率及单在途采集，避免阻塞心跳。
type Dispatcher struct {
	Sources      []config.LogSource
	lock         sync.Mutex
	active       bool
	hostRequests []time.Time
	users        map[string][]time.Time
}

// Collect 在采集前二次核验权限、能力、期限、白名单和配额。
func (dispatcher *Dispatcher) Collect(ctx context.Context, envelope protocol.Envelope, binding Binding) Response {
	request, err := decodeRequest(envelope, binding, time.Now())
	if err != nil {
		request.HostID = binding.HostID
		return rejection(request, "REJECTED", err.Error())
	}
	if !dispatcher.reserve(request.Authorization.UserID, time.Now()) {
		return rejection(request, "REJECTED", "EVIDENCE_RATE_LIMITED")
	}
	defer dispatcher.release()
	deadline, _ := time.Parse(time.RFC3339Nano, request.Deadline)
	ctx, cancel := context.WithDeadline(ctx, deadline)
	defer cancel()
	var response Response
	if request.EvidenceType == "PROCESS_SNAPSHOT" {
		response = processResponse(ctx, request)
	} else {
		response = dispatcher.logResponse(ctx, request)
	}
	if ctx.Err() != nil {
		return rejection(request, "REJECTED", "EVIDENCE_DEADLINE_EXCEEDED")
	}
	return response
}

// decodeRequest 验证九字段信封关联和完整批准参数，拒绝旧代次及额外能力。
func decodeRequest(envelope protocol.Envelope, binding Binding, now time.Time) (Request, error) {
	var request Request
	if strictjson.Decode(envelope.Payload, &request) != nil {
		return request, errors.New("EVIDENCE_REQUEST_INVALID")
	}
	if !validRequestBinding(envelope, request, binding) {
		return request, errors.New("EVIDENCE_BINDING_MISMATCH")
	}
	authorization := request.Authorization
	if !protocol.ValidEntityID(authorization.UserID) || authorization.HostID != binding.HostID || authorization.Action != "evidence:read" || authorization.PolicyVersion != "evidence-v1" || authorization.RecoveryGeneration != binding.RecoveryGeneration || !validPermissionVersion(envelope.Payload, authorization.PermissionVersion) {
		return request, errors.New("EVIDENCE_AUTHORIZATION_REJECTED")
	}
	deadline, err := time.Parse(time.RFC3339Nano, request.Deadline)
	if err != nil || !protocol.ValidUTC(request.Deadline) || !deadline.After(now) || deadline.Sub(now) > 10*time.Second {
		return request, errors.New("EVIDENCE_DEADLINE_INVALID")
	}
	if err := validateParameterProperties(envelope.Payload, request.EvidenceType); err != nil {
		return request, err
	}
	return request, validateParameters(request)
}

// validRequestBinding 同时核对实体十进制身份、随机请求关联与本地可信连接，远端不能改绑。
func validRequestBinding(envelope protocol.Envelope, request Request, binding Binding) bool {
	return envelope.Type == "EVIDENCE_REQUEST" && envelope.CorrelationID == nil &&
		protocol.ValidUUID(request.CorrelationID) && request.CorrelationID == envelope.MessageID &&
		protocol.ValidEntityID(request.HostID) && request.HostID == binding.HostID &&
		protocol.ValidEntityID(request.AgentID) && request.AgentID == binding.AgentID &&
		request.ConnectionEpoch == binding.Epoch && envelope.ConnectionEpoch == binding.Epoch
}

// validPermissionVersion 保留数据库初始版本零，并拒绝缺失、null 和跨语言不安全整数。
func validPermissionVersion(payload []byte, version uint64) bool {
	var properties map[string]json.RawMessage
	if json.Unmarshal(payload, &properties) != nil {
		return false
	}
	var authorization map[string]json.RawMessage
	if json.Unmarshal(properties["authorization"], &authorization) != nil {
		return false
	}
	encoded, exists := authorization["permissionVersion"]
	return exists && string(encoded) != "null" && version <= protocol.MaxSafeInteger
}

// validateParameterProperties 区分未提交与显式 null 的无关字段，阻止绕过类型化参数白名单。
func validateParameterProperties(payload []byte, evidenceType string) error {
	var properties map[string]json.RawMessage
	_ = json.Unmarshal(payload, &properties)
	var parameters map[string]json.RawMessage
	if json.Unmarshal(properties["parameters"], &parameters) != nil || parameters == nil {
		return errors.New("EVIDENCE_PARAMETERS_INVALID")
	}
	allowed := map[string]bool{"limit": true, "sampleWindowMs": true}
	if evidenceType == "LOG_WINDOW" {
		allowed = map[string]bool{"limit": true, "sourceId": true, "start": true, "end": true}
	}
	for name, encoded := range parameters {
		if !allowed[name] || string(encoded) == "null" {
			return errors.New("EVIDENCE_PARAMETERS_INVALID")
		}
	}
	return nil
}

// validateParameters 按类型排除无关字段，不能将日志请求变为任意文件入口。
func validateParameters(request Request) error {
	parameters := request.Parameters
	if request.EvidenceType == "PROCESS_SNAPSHOT" {
		if parameters.Limit < 1 || parameters.Limit > 100 || parameters.SourceID != nil || parameters.Start != nil || parameters.End != nil {
			return errors.New("PROCESS_PARAMETERS_INVALID")
		}
		if parameters.SampleWindowMs != nil && (*parameters.SampleWindowMs < 250 || *parameters.SampleWindowMs > 1000) {
			return errors.New("PROCESS_SAMPLE_WINDOW_INVALID")
		}
		return nil
	}
	if request.EvidenceType != "LOG_WINDOW" || parameters.SampleWindowMs != nil || parameters.SourceID == nil || parameters.Start == nil || parameters.End == nil || parameters.Limit < 1 || parameters.Limit > 200 {
		return errors.New("LOG_PARAMETERS_INVALID")
	}
	start, startErr := time.Parse(time.RFC3339Nano, *parameters.Start)
	end, endErr := time.Parse(time.RFC3339Nano, *parameters.End)
	if startErr != nil || endErr != nil || !protocol.ValidUTC(*parameters.Start) || !protocol.ValidUTC(*parameters.End) || !end.After(start) || end.Sub(start) > 15*time.Minute || end.After(time.Now().Add(time.Second)) {
		return errors.New("LOG_WINDOW_INVALID")
	}
	return nil
}

// reserve 使用每分钟六次及全主机单在途配额，并删除已过期用户以保持状态有界。
func (dispatcher *Dispatcher) reserve(userID string, now time.Time) bool {
	dispatcher.lock.Lock()
	defer dispatcher.lock.Unlock()
	if dispatcher.users == nil {
		dispatcher.users = make(map[string][]time.Time)
	}
	for user, times := range dispatcher.users {
		times = recentRequests(times, now)
		if len(times) == 0 {
			delete(dispatcher.users, user)
		} else {
			dispatcher.users[user] = times
		}
	}
	dispatcher.hostRequests = recentRequests(dispatcher.hostRequests, now)
	if dispatcher.active || len(dispatcher.hostRequests) >= 6 || len(dispatcher.users[userID]) >= 6 {
		return false
	}
	dispatcher.active = true
	dispatcher.hostRequests = append(dispatcher.hostRequests, now)
	dispatcher.users[userID] = append(dispatcher.users[userID], now)
	return true
}

// recentRequests 保留半开一分钟窗口中的有效请求。
func recentRequests(requests []time.Time, now time.Time) []time.Time {
	retained := requests[:0]
	for _, at := range requests {
		if now.Sub(at) < time.Minute {
			retained = append(retained, at)
		}
	}
	return retained
}

// release 在所有成功、拒绝和取消路径释放主机单在途槽。
func (dispatcher *Dispatcher) release() {
	dispatcher.lock.Lock()
	defer dispatcher.lock.Unlock()
	dispatcher.active = false
}

// rejection 构造固定失败元数据，拒绝时不附带任何敏感来源原文。
func rejection(request Request, status, reason string) Response {
	source := "os-process"
	if request.Parameters.SourceID != nil {
		source = *request.Parameters.SourceID
	}
	return Response{EvidenceType: request.EvidenceType, HostID: request.HostID, Status: status, Reason: reason, CollectedAt: time.Now().UTC().Format(time.RFC3339Nano), Source: source, Quality: []string{reason}, Content: map[string]any{}}
}

// ValidateResponse 在编码后再检查类型化结果预算，完整信封仍由连接层二次限长。
func ValidateResponse(response Response) error {
	encoded, err := json.Marshal(response)
	if err != nil || len(encoded) > protocol.MaxFrameBytes-4096 {
		return errors.New("EVIDENCE_RESPONSE_TOO_LARGE")
	}
	return nil
}
