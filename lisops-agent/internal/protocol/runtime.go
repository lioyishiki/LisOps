// Package protocol 校验共享信封和消息负载，并维护单连接的有限防重放窗口。
package protocol

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

// MaxFrameBytes 限制重组后单条 WebSocket 消息的字节数。
const MaxFrameBytes = 262144

// MaxSafeInteger 是跨 Java、Go 与 JSON 客户端可精确表示的最大安全整数。
const MaxSafeInteger uint64 = 9007199254740991

var identifier = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$`)
var canonicalUUID = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)
var generation = regexp.MustCompile(`^[A-Za-z0-9_-]{43}$`)
var nonce = regexp.MustCompile(`^[A-Za-z0-9._:-]{1,128}$`)
var capabilityName = regexp.MustCompile(`^[A-Z][A-Z0-9_]{0,63}$`)
var timestampPattern = regexp.MustCompile(`^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,9})?Z$`)
var payloadValidators = map[string]func(*DecodedMessage) error{
	"CONNECTION_READY":    validateReady,
	"HEARTBEAT":           validateHeartbeat,
	"HEARTBEAT_ACK":       validateAck,
	"PROBE_REQUEST":       validateProbeRequest,
	"PROBE_RESPONSE":      validateProbeResponse,
	"METRICS_BATCH":       validateMetricBatch,
	"METRICS_ACK":         validateMetricAck,
	"METRICS_DISCARD":     validateDiscard,
	"METRICS_DISCARD_ACK": validateDiscardAck,
	"EVIDENCE_REQUEST":    validateEvidenceRequest,
	"EVIDENCE_RESPONSE":   validateEvidenceResponse,
	"TASK_DISPATCH":       validateTaskDispatch,
	"TASK_CANCEL":         validateTaskCancel,
	"TASK_ACK":            validateTaskAck,
	"TASK_OUTPUT":         validateTaskOutput,
	"TASK_RESULT":         validateTaskResult,
	"TASK_RESULT_ACK":     validateTaskResultAck,
}

// Ready 承载网关为当前连接确认的正式心跳周期和恢复代际。
type Ready struct {
	HeartbeatSeconds   uint64 `json:"heartbeatSeconds"`
	RecoveryGeneration string `json:"recoveryGeneration"`
}

// BasicInfo 承载探针平台、主机名、版本和能力声明，不包含命令执行或文件访问能力。
type BasicInfo struct {
	Platform     string   `json:"platform"`
	Hostname     string   `json:"hostname"`
	AgentVersion string   `json:"agentVersion"`
	Capabilities []string `json:"capabilities"`
}

// ProbeRequest 承载平台随机值，用于确认响应属于本次连通探测。
type ProbeRequest struct {
	Nonce string `json:"nonce"`
}

// ProbeResponse 承载基础信息和原样返回的随机值，由关联 ID 绑定到探测请求。
type ProbeResponse struct {
	BasicInfo
	Nonce string `json:"nonce"`
}

// HeartbeatAck 承载平台接收心跳的 UTC 时间，供探针确认当前连接仍有效。
type HeartbeatAck struct {
	ReceivedAt string `json:"receivedAt"`
}

// Decode 在消息边界校验大小、严格字段和九字段信封，再验证协议语义。
//
// encoded 是一条完整消息的原始 JSON 字节；任一结构或语义约束失败都会返回错误。
// 错误返回时信封可能已经部分解码，调用方必须先检查错误再使用结果。
func Decode(encoded []byte) (Envelope, error) {
	message, err := DecodeMessage(encoded)
	return message.Envelope, err
}

// DecodedMessage 保存已校验信封与类型化回执，供会话关联检查直接复用。
//
// 回执指针仅在对应消息类型且解码成功时有效；调用方必须先检查解码错误。
type DecodedMessage struct {
	Envelope   Envelope
	MetricAck  *MetricAck
	SummaryAck *SummaryAck
}

// DecodeMessage 校验完整消息，并保留协议层已严格解码的回执，避免会话层重复解析。
//
// 大小、严格字段、信封与负载语义沿用 Decode 的约束；返回错误时不得使用消息内容。
func DecodeMessage(encoded []byte) (DecodedMessage, error) {
	var message DecodedMessage
	if len(encoded) > MaxFrameBytes {
		return message, errors.New("FRAME_TOO_LARGE")
	}
	if err := strictjson.Decode(encoded, &message.Envelope); err != nil {
		return message, errors.New("INVALID_JSON")
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(encoded, &fields); err != nil || len(fields) != 9 {
		return message, errors.New("INVALID_ENVELOPE")
	}
	for name, field := range fields {
		if name != "correlationId" && string(field) == "null" {
			return message, errors.New("INVALID_ENVELOPE")
		}
	}
	err := validateMessage(&message)
	return message, err
}

// Validate 验证协议版本、标识、UTC 时间和安全整数，随后按消息类型校验负载。
//
// 所有约束满足时返回 nil；本方法不验证连接归属、当前身份或消息是否重放。
func Validate(envelope Envelope) error {
	message := DecodedMessage{Envelope: envelope}
	return validateMessage(&message)
}

// validateMessage 按既有顺序校验信封与负载，并把已解析回执保存在当前消息内。
func validateMessage(message *DecodedMessage) error {
	envelope := message.Envelope
	if envelope.ProtocolVersion != Version || !ValidID(envelope.MessageID) || !ValidEntityID(envelope.AgentID) {
		return errors.New("INVALID_ENVELOPE")
	}
	if !safePositive(envelope.ConnectionEpoch) || !safePositive(envelope.Sequence) || !ValidUTC(envelope.SentAt) {
		return errors.New("INVALID_ENVELOPE")
	}
	if envelope.CorrelationID != nil && !ValidID(*envelope.CorrelationID) {
		return errors.New("INVALID_CORRELATION")
	}
	return validatePayload(message)
}

// ValidID 判断消息或关联标识是否满足协议允许的字符与长度。
func ValidID(candidate string) bool { return identifier.MatchString(candidate) }

// ValidEntityID 仅接受正 int64 的规范十进制文本，避免实体身份经过浮点数或非规范别名。
func ValidEntityID(candidate string) bool {
	identity, err := strconv.ParseInt(candidate, 10, 64)
	return err == nil && identity > 0 && strconv.FormatInt(identity, 10) == candidate
}

// ValidUUID 只接受随机样本、代际和关联使用的小写连字符形式。
func ValidUUID(candidate string) bool { return canonicalUUID.MatchString(candidate) }

// ValidUTC 同时校验真实日期时间与 Z 结尾格式，拒绝非 UTC 或非约定精度的时间。
func ValidUTC(candidate string) bool {
	_, err := time.Parse(time.RFC3339Nano, candidate)
	return err == nil && timestampPattern.MatchString(candidate)
}

// NewMessageID 用密码学随机源生成消息标识，避免不同连接间发生可预测的重复。
//
// 成功返回 16 字节熵的十六进制文本；随机源不可用时返回空字符串及底层错误。
func NewMessageID() (string, error) {
	var entropy [16]byte
	if _, err := rand.Read(entropy[:]); err != nil {
		return "", err
	}
	return hex.EncodeToString(entropy[:]), nil
}

// safePositive 限制序列与代次为正安全整数，确保 Java、Go、JSON 客户端精确互通。
func safePositive(integer uint64) bool { return integer > 0 && integer <= MaxSafeInteger }

// validatePayload 只分派协议明确支持的消息类型，拒绝扩展或未知操作。
func validatePayload(message *DecodedMessage) error {
	envelope := message.Envelope
	validator, supported := payloadValidators[envelope.Type]
	if !supported {
		return errors.New("UNSUPPORTED_MESSAGE")
	}
	return validator(message)
}

// validateReady 校验 READY 的十秒正式心跳、恢复代际及无关联请求约束。
func validateReady(message *DecodedMessage) error {
	envelope := message.Envelope
	var ready Ready
	if err := strictjson.Decode(envelope.Payload, &ready); err != nil || ready.HeartbeatSeconds != 10 || !ValidGeneration(ready.RecoveryGeneration) || envelope.CorrelationID != nil {
		return errors.New("INVALID_READY")
	}
	return nil
}

// validateHeartbeat 校验心跳基础信息，并禁止把主动心跳伪装为关联响应。
func validateHeartbeat(message *DecodedMessage) error {
	envelope := message.Envelope
	var basic BasicInfo
	if err := strictjson.Decode(envelope.Payload, &basic); err != nil || !validBasic(basic) || envelope.CorrelationID != nil {
		return errors.New("INVALID_HEARTBEAT")
	}
	return nil
}

// validateAck 校验平台接收时间，并要求 ACK 关联一个先前心跳。
func validateAck(message *DecodedMessage) error {
	envelope := message.Envelope
	var ack HeartbeatAck
	if err := strictjson.Decode(envelope.Payload, &ack); err != nil || !ValidUTC(ack.ReceivedAt) || envelope.CorrelationID == nil {
		return errors.New("INVALID_ACK")
	}
	return nil
}

// validateProbeRequest 校验探测随机值，并要求请求本身没有响应关联标识。
func validateProbeRequest(message *DecodedMessage) error {
	envelope := message.Envelope
	var probe ProbeRequest
	if err := strictjson.Decode(envelope.Payload, &probe); err != nil || !nonce.MatchString(probe.Nonce) || envelope.CorrelationID != nil {
		return errors.New("INVALID_PROBE")
	}
	return nil
}

// validateProbeResponse 校验探测基础信息、有效能力和随机值，并要求关联原请求。
func validateProbeResponse(message *DecodedMessage) error {
	envelope := message.Envelope
	var probe ProbeResponse
	if err := strictjson.Decode(envelope.Payload, &probe); err != nil || !validBasic(probe.BasicInfo) || !effectiveCapabilities(probe.Capabilities) || !nonce.MatchString(probe.Nonce) || envelope.CorrelationID == nil {
		return errors.New("INVALID_PROBE")
	}
	return nil
}

// validBasic 校验平台、文本和不重复的能力声明，限制声明规模而不自动启用未知能力。
func validBasic(basic BasicInfo) bool {
	if basic.Platform != "linux-amd64" && basic.Platform != "windows-amd64" {
		return false
	}
	if !safeText(basic.Hostname, 253) || !safeText(basic.AgentVersion, 64) || len(basic.Capabilities) > 64 || basic.Capabilities == nil {
		return false
	}
	seen := make(map[string]bool)
	for _, capability := range basic.Capabilities {
		if !capabilityName.MatchString(capability) || seen[capability] {
			return false
		}
		seen[capability] = true
	}
	return true
}

// ValidGeneration 判断恢复代际是否为固定长度的 URL 安全标识。
func ValidGeneration(candidate string) bool { return generation.MatchString(candidate) }

// effectiveCapabilities 限制探测响应只携带当前实现的只读能力。
func effectiveCapabilities(capabilities []string) bool {
	if len(capabilities) > 6 {
		return false
	}
	for _, capability := range capabilities {
		if capability != "BASIC_INFO" && capability != "HEARTBEAT" && capability != "METRICS" && capability != "PROCESS_SNAPSHOT" && capability != "LOG_WINDOW" && capability != "TASK_EXECUTION" {
			return false
		}
	}
	return true
}

// safeText 按 Unicode 字符数限制非空文本，并拒绝控制字符进入协议内容。
func safeText(candidate string, maximum int) bool {
	if strings.TrimSpace(candidate) == "" || utf8.RuneCountInString(candidate) > maximum {
		return false
	}
	for _, character := range candidate {
		if unicode.IsControl(character) {
			return false
		}
	}
	return true
}
