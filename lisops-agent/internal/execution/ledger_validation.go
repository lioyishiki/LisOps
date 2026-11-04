package execution

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"time"
	"unicode/utf8"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/runner"
)

// validateStoredRecord 将磁盘视为输入边界，损坏账本必须拒绝启动而不是回退为未执行。
func validateStoredRecord(record Record) error {
	if err := validateStoredRequest(record.Request); err != nil {
		return err
	}
	if record.CreatedAt.IsZero() {
		return errors.New("EXECUTION_LEDGER_INVALID")
	}
	if record.Started != nil && (record.Started.PID <= 0 || record.Started.At.IsZero()) {
		return errors.New("EXECUTION_LEDGER_INVALID")
	}
	switch record.State {
	case "RESERVED":
		if record.Started == nil && record.Outcome == nil && !record.Acknowledged {
			return nil
		}
	case "RUNNING":
		if record.Started != nil && record.Outcome == nil && !record.Acknowledged {
			return nil
		}
	case "COMPLETED", "UNKNOWN":
		return validateStoredOutcome(record)
	}
	return errors.New("EXECUTION_LEDGER_INVALID")
}

// validateStoredRequest 复用线协议与命令目录，避免持久恢复绕过实时派发的限制。
func validateStoredRequest(request protocol.TaskDispatch) error {
	encoded, err := json.Marshal(request)
	if err != nil {
		return err
	}
	envelope := protocol.Envelope{ProtocolVersion: protocol.Version, MessageID: "ledger-validation", AgentID: "1", ConnectionEpoch: 1, Sequence: 1, Type: "TASK_DISPATCH", SentAt: time.Now().UTC().Format(time.RFC3339Nano), Payload: encoded}
	if err := protocol.Validate(envelope); err != nil {
		return errors.New("EXECUTION_LEDGER_INVALID")
	}
	command, err := runner.Build(request.CommandID, request.CatalogVersion, request.Args)
	if err != nil || runner.Hash(command) != request.CommandHash {
		return errors.New("EXECUTION_LEDGER_INVALID")
	}
	return nil
}

// validateStoredOutcome 对照完整输出验证总字节与稳定摘要，防止损坏结果被确认删除。
func validateStoredOutcome(record Record) error {
	outcome := record.Outcome
	if outcome == nil || outcome.FinishedAt.IsZero() {
		return errors.New("EXECUTION_LEDGER_INVALID")
	}
	if record.State == "UNKNOWN" && (!outcome.RequiresManualReview || outcome.Reason != "EXECUTION_RESULT_UNKNOWN") {
		return errors.New("EXECUTION_LEDGER_INVALID")
	}
	encoded, err := json.Marshal(Result(record))
	correlation := "ledger-validation"
	envelope := protocol.Envelope{ProtocolVersion: protocol.Version, MessageID: correlation, AgentID: "1", ConnectionEpoch: 1, Sequence: 1, CorrelationID: &correlation, Type: "TASK_RESULT", SentAt: time.Now().UTC().Format(time.RFC3339Nano), Payload: encoded}
	if err != nil || protocol.Validate(envelope) != nil {
		return errors.New("EXECUTION_LEDGER_INVALID")
	}
	return validateStoredOutput(outcome.Output)
}

// validateStoredOutput 要求块顺序连续、文本有效且字节预算为两条流合计。
func validateStoredOutput(output runner.Output) error {
	digest := sha256.New()
	bytes := 0
	if output.Chunks == nil || len(output.Chunks) > 1024 {
		return errors.New("EXECUTION_LEDGER_INVALID")
	}
	for index, chunk := range output.Chunks {
		if chunk.Index != index || len(chunk.Text) > 16384 || !utf8.ValidString(chunk.Text) || chunk.Stream != "stdout" && chunk.Stream != "stderr" {
			return errors.New("EXECUTION_LEDGER_INVALID")
		}
		bytes += len(chunk.Text)
		digest.Write([]byte(chunk.Text))
	}
	if bytes != output.Bytes || bytes > runner.OutputLimit || hex.EncodeToString(digest.Sum(nil)) != output.Hash {
		return errors.New("EXECUTION_LEDGER_INVALID")
	}
	return nil
}
