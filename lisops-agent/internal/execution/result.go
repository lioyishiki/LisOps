package execution

import (
	"crypto/sha256"
	"encoding/hex"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/runner"
)

// unknownOutcome 不把未知退出当成取消证明，保留 PID 证据且要求人工复核。
func unknownOutcome(record Record) *runner.Outcome {
	digest := sha256.Sum256(nil)
	return &runner.Outcome{Status: "FAILED", Started: record.Started, FinishedAt: time.Now().UTC(), Reason: "EXECUTION_RESULT_UNKNOWN", RequiresManualReview: true, Output: runner.Output{Chunks: []runner.Chunk{}, Hash: hex.EncodeToString(digest[:])}}
}

// StartedAck 仅根据实际保存的启动证明构建执行确认。
func StartedAck(record Record) protocol.TaskAck {
	started := record.Started.At.UTC().Format(time.RFC3339Nano)
	pid := record.Started.PID
	return protocol.TaskAck{TaskID: record.Request.TaskID, Attempt: record.Request.Attempt, CommandHash: record.Request.CommandHash, Status: "STARTED", PID: &pid, StartedAt: &started, Reason: "PROCESS_STARTED"}
}

// Result 将持久结果映射为最终元数据，不重复携带大块输出。
func Result(record Record) protocol.TaskResult {
	outcome := record.Outcome
	var started *string
	if outcome.Started != nil {
		text := outcome.Started.At.UTC().Format(time.RFC3339Nano)
		started = &text
	}
	return protocol.TaskResult{TaskID: record.Request.TaskID, Attempt: record.Request.Attempt, CommandHash: record.Request.CommandHash, Status: outcome.Status, ExitCode: outcome.ExitCode, StartedAt: started, FinishedAt: outcome.FinishedAt.UTC().Format(time.RFC3339Nano), RequiresManualReview: outcome.RequiresManualReview, Reason: outcome.Reason, Truncated: outcome.Output.Truncated, OutputChunks: len(outcome.Output.Chunks), OutputBytes: outcome.Output.Bytes, OutputHash: outcome.Output.Hash}
}

// OutputChunk 将已持久脱敏内容绑定到原始 taskId/attempt/hash 进行幂等重放。
func OutputChunk(record Record, index int) protocol.TaskOutput {
	chunk := record.Outcome.Output.Chunks[index]
	return protocol.TaskOutput{TaskID: record.Request.TaskID, Attempt: record.Request.Attempt, CommandHash: record.Request.CommandHash, Index: chunk.Index, Stream: chunk.Stream, Text: chunk.Text}
}
