package protocol

import (
	"encoding/json"
	"errors"
	"regexp"
	"strings"
	"unicode/utf8"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

var taskDigest = regexp.MustCompile(`^[0-9a-f]{64}$`)
var taskReason = regexp.MustCompile(`^[A-Z0-9_]{0,128}$`)

// TaskDispatch 只接受目录键与独立参数，身份和连接代次由九字段信封绑定。
type TaskDispatch struct {
	TaskID             string   `json:"taskId"`
	Attempt            int      `json:"attempt"`
	HostID             string   `json:"hostId"`
	CommandID          string   `json:"commandId"`
	CatalogVersion     int      `json:"catalogVersion"`
	Args               []string `json:"args"`
	CommandHash        string   `json:"commandHash"`
	Deadline           string   `json:"deadline"`
	RecoveryGeneration string   `json:"recoveryGeneration"`
}

// TaskCancel 仅关联已知执行，不携带可扩展命令或取消其他任务的路径。
type TaskCancel struct {
	TaskID      string `json:"taskId"`
	Attempt     int    `json:"attempt"`
	CommandHash string `json:"commandHash"`
}

// TaskAck 区分进程实际启动与明确拒绝，拒绝不伪造 PID 或开始时间。
type TaskAck struct {
	TaskID      string  `json:"taskId"`
	Attempt     int     `json:"attempt"`
	CommandHash string  `json:"commandHash"`
	Status      string  `json:"status"`
	PID         *int    `json:"pid"`
	StartedAt   *string `json:"startedAt"`
	Reason      string  `json:"reason"`
}

// TaskOutput 保存脱敏分块序号，控制面按任务与执行次数去重。
type TaskOutput struct {
	TaskID      string `json:"taskId"`
	Attempt     int    `json:"attempt"`
	CommandHash string `json:"commandHash"`
	Index       int    `json:"index"`
	Stream      string `json:"stream"`
	Text        string `json:"text"`
}

// TaskResult 是最终退出证据，未知恢复窗口必须显式要求人工复核。
type TaskResult struct {
	TaskID               string  `json:"taskId"`
	Attempt              int     `json:"attempt"`
	CommandHash          string  `json:"commandHash"`
	Status               string  `json:"status"`
	ExitCode             *int    `json:"exitCode"`
	StartedAt            *string `json:"startedAt"`
	FinishedAt           string  `json:"finishedAt"`
	RequiresManualReview bool    `json:"requiresManualReview"`
	Reason               string  `json:"reason"`
	Truncated            bool    `json:"truncated"`
	OutputChunks         int     `json:"outputChunks"`
	OutputBytes          int     `json:"outputBytes"`
	OutputHash           string  `json:"outputHash"`
}

// TaskResultAck 仅确认控制面已持久保存且验证摘要的完整结果。
type TaskResultAck struct {
	TaskID      string `json:"taskId"`
	Attempt     int    `json:"attempt"`
	CommandHash string `json:"commandHash"`
	OutputHash  string `json:"outputHash"`
}

// validateTaskDispatch 在信封边界拒绝缺失身份、未知参数类型和无效摘要。
func validateTaskDispatch(message *DecodedMessage) error {
	var request TaskDispatch
	if decodeTaskPayload(message, &request, "taskId attempt hostId commandId catalogVersion args commandHash deadline recoveryGeneration", "") != nil || !validDispatchFields(request) || message.Envelope.CorrelationID != nil {
		return errors.New("INVALID_TASK_DISPATCH")
	}
	allowed := map[string]map[string]bool{"uname": {"-a": true, "-s": true, "-r": true, "-m": true}, "id": {"-u": true, "-g": true, "-G": true}}
	options, exists := allowed[request.CommandID]
	if !exists || len(request.Args) == 1 && !options[request.Args[0]] {
		return errors.New("INVALID_TASK_DISPATCH")
	}
	return nil
}

// validDispatchFields 仅检查结构合同；命令目录与摘要仍在执行边界再次验证。
func validDispatchFields(request TaskDispatch) bool {
	return validTaskIdentity(request.TaskID, request.Attempt, request.CommandHash) && ValidEntityID(request.HostID) && request.CatalogVersion == 1 && ValidUTC(request.Deadline) && ValidGeneration(request.RecoveryGeneration) && request.Args != nil && len(request.Args) <= 1
}

// validTaskIdentity 限定 taskId 为雪花十进制身份，attempt 与哈希不可使用别名。
func validTaskIdentity(taskID string, attempt int, hash string) bool {
	return ValidEntityID(taskID) && attempt >= 1 && attempt <= 100 && taskDigest.MatchString(hash)
}

// validateTaskCancel 只接收完整的无关联取消意图。
func validateTaskCancel(message *DecodedMessage) error {
	var request TaskCancel
	if decodeTaskPayload(message, &request, "taskId attempt commandHash", "") != nil || !validTaskIdentity(request.TaskID, request.Attempt, request.CommandHash) || message.Envelope.CorrelationID != nil {
		return errors.New("INVALID_TASK_CANCEL")
	}
	return nil
}

// validateTaskAck 要求实际开始带 PID 与时间，拒绝则两者必须为空。
func validateTaskAck(message *DecodedMessage) error {
	var ack TaskAck
	if decodeTaskPayload(message, &ack, "taskId attempt commandHash status pid startedAt reason", "pid startedAt") != nil || !validTaskIdentity(ack.TaskID, ack.Attempt, ack.CommandHash) || !taskReason.MatchString(ack.Reason) || message.Envelope.CorrelationID == nil {
		return errors.New("INVALID_TASK_ACK")
	}
	if ack.Status == "STARTED" && ack.PID != nil && *ack.PID > 0 && *ack.PID <= 2147483647 && ack.StartedAt != nil && ValidUTC(*ack.StartedAt) {
		return nil
	}
	if ack.Status == "REJECTED" && ack.PID == nil && ack.StartedAt == nil {
		return nil
	}
	return errors.New("INVALID_TASK_ACK")
}

// validateTaskOutput 校验 UTF-8 字节预算而非字符数，避免汉字放大单块载荷。
func validateTaskOutput(message *DecodedMessage) error {
	var chunk TaskOutput
	if decodeTaskPayload(message, &chunk, "taskId attempt commandHash index stream text", "") != nil || !validOutputFields(chunk) || message.Envelope.CorrelationID == nil {
		return errors.New("INVALID_TASK_OUTPUT")
	}
	return nil
}

// validOutputFields 把来源、序号和字节预算作为同一个输出块边界校验。
func validOutputFields(chunk TaskOutput) bool {
	return validTaskIdentity(chunk.TaskID, chunk.Attempt, chunk.CommandHash) && chunk.Index >= 0 && chunk.Index < 1024 && (chunk.Stream == "stdout" || chunk.Stream == "stderr") && utf8.ValidString(chunk.Text) && len(chunk.Text) <= 16384
}

// validateTaskResult 限定四个执行终态，不允许 UNKNOWN 等伪主状态进入协议。
func validateTaskResult(message *DecodedMessage) error {
	var receipt TaskResult
	if decodeTaskPayload(message, &receipt, "taskId attempt commandHash status exitCode startedAt finishedAt requiresManualReview reason truncated outputChunks outputBytes outputHash", "exitCode startedAt") != nil || !validResultFields(receipt) || message.Envelope.CorrelationID == nil {
		return errors.New("INVALID_TASK_RESULT")
	}
	if receipt.ExitCode != nil && (*receipt.ExitCode < -2147483648 || *receipt.ExitCode > 2147483647) {
		return errors.New("INVALID_TASK_RESULT")
	}
	if receipt.StartedAt != nil && !ValidUTC(*receipt.StartedAt) {
		return errors.New("INVALID_TASK_RESULT")
	}
	switch receipt.Status {
	case "SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT":
		return nil
	}
	return errors.New("INVALID_TASK_RESULT")
}

// validResultFields 校验身份、结束时间及完整输出摘要的有限范围。
func validResultFields(receipt TaskResult) bool {
	return validTaskIdentity(receipt.TaskID, receipt.Attempt, receipt.CommandHash) && ValidUTC(receipt.FinishedAt) && taskReason.MatchString(receipt.Reason) && validResultBudget(receipt)
}

// validResultBudget 约束汇总的两条输出流，不能把每流预算累加为两倍。
func validResultBudget(receipt TaskResult) bool {
	return receipt.OutputChunks >= 0 && receipt.OutputChunks <= 1024 && receipt.OutputBytes >= 0 && receipt.OutputBytes <= 1048576 && taskDigest.MatchString(receipt.OutputHash)
}

// validateTaskResultAck 在删除待确认标记前校验完整身份及输出摘要。
func validateTaskResultAck(message *DecodedMessage) error {
	var ack TaskResultAck
	if decodeTaskPayload(message, &ack, "taskId attempt commandHash outputHash", "") != nil || !validTaskIdentity(ack.TaskID, ack.Attempt, ack.CommandHash) || !taskDigest.MatchString(ack.OutputHash) || message.Envelope.CorrelationID == nil {
		return errors.New("INVALID_TASK_RESULT_ACK")
	}
	return nil
}

// decodeTaskPayload 区分显式 null、缺失与零值；严格解析器继续拥有重复键及未知字段规则。
func decodeTaskPayload(message *DecodedMessage, target any, required, nullables string) error {
	if err := strictjson.Decode(message.Envelope.Payload, target); err != nil {
		return err
	}
	var fields map[string]json.RawMessage
	if json.Unmarshal(message.Envelope.Payload, &fields) != nil || len(fields) != len(strings.Fields(required)) {
		return errors.New("INVALID_TASK_FIELDS")
	}
	for name, encoded := range fields {
		if string(encoded) == "null" && !strings.Contains(" "+nullables+" ", " "+name+" ") {
			return errors.New("INVALID_TASK_FIELDS")
		}
	}
	return nil
}
