package connection

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/execution"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/runner"
)

// taskExchangeProof 保存两次真实 WSS 会话中观察到的进程及结果，不用 MQ 确认冒充执行。
type taskExchangeProof struct {
	pid    int
	result protocol.TaskResult
	err    error
}

// TestRealWSSTaskResultSurvivesDisconnect 验证结果确认丢失后重连重放同一 PID 与输出摘要。
func TestRealWSSTaskResultSurvivesDisconnect(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()
	enrolled := fixtureIdentity()
	hostID := "240000000000000171"
	executor, err := execution.NewRuntime(filepath.Join(t.TempDir(), "ledger"), execution.Binding{HostID: hostID, AgentID: enrolled.AgentID, RecoveryGeneration: enrolled.RecoveryGeneration})
	if err != nil {
		t.Fatal(err)
	}
	executor.Start(ctx)
	defer executor.Close()
	var epochs atomic.Uint64
	proofs := make(chan taskExchangeProof, 2)
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
		socket, err := websocket.Accept(w, request, nil)
		if err != nil {
			proofs <- taskExchangeProof{err: err}
			return
		}
		defer socket.CloseNow()
		epoch := epochs.Add(1)
		proofs <- exchangeTask(ctx, socket, taskSessionFixture{agentID: enrolled.AgentID, hostID: hostID, generation: enrolled.RecoveryGeneration, epoch: epoch})
		if epoch == 2 {
			_, _, _ = socket.Read(ctx)
		}
	}))
	defer server.Close()
	client := Client{Endpoint: strings.Replace(server.URL, "https:", "wss:", 1) + "/agent/v1/connect", HTTPClient: server.Client(), Identity: enrolled, HostID: hostID, Execution: executor, Basic: protocol.BasicInfo{Platform: "linux-amd64", Hostname: "fixture", AgentVersion: "0.6.0", Capabilities: []string{"BASIC_INFO", "HEARTBEAT", "TASK_EXECUTION"}}, Logger: slog.New(slog.NewTextHandler(io.Discard, nil))}
	finished := make(chan error, 1)
	go func() { finished <- client.run(ctx, 50*time.Millisecond) }()
	first, second := <-proofs, <-proofs
	if first.err != nil || second.err != nil || first.pid <= 0 || first.pid != second.pid || first.result.OutputHash != second.result.OutputHash || second.result.Status != "SUCCEEDED" {
		t.Fatalf("replay invalid: first=%+v second=%+v", first, second)
	}
	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		records, err := executor.Pending()
		if err != nil {
			t.Fatal(err)
		}
		if len(records) == 0 {
			break
		}
		time.Sleep(time.Millisecond)
	}
	records, err := executor.Pending()
	if err != nil || len(records) != 0 {
		t.Fatal("result ack not persisted", err)
	}
	cancel()
	if err := <-finished; err != nil {
		t.Fatal(err)
	}
}

// taskSessionFixture 限定测试服务器的本次可信身份与 epoch。
type taskSessionFixture struct {
	agentID, hostID, generation string
	epoch                       uint64
}

// exchangeTask 第一轮丢弃结果确认，第二轮仅接收账本重放并发送完整摘要确认。
func exchangeTask(ctx context.Context, socket *websocket.Conn, fixture taskSessionFixture) taskExchangeProof {
	base := protocol.Envelope{ProtocolVersion: 1, MessageID: "ready", AgentID: fixture.agentID, ConnectionEpoch: fixture.epoch, Sequence: 1, Type: "CONNECTION_READY", SentAt: time.Now().UTC().Format(time.RFC3339Nano)}
	if err := writeFixtureFrame(ctx, socket, base, protocol.Ready{HeartbeatSeconds: 10, RecoveryGeneration: fixture.generation}); err != nil {
		return taskExchangeProof{err: err}
	}
	if fixture.epoch == 1 {
		command, _ := runner.Build("uname", 1, []string{})
		base.Sequence++
		dispatch := base
		dispatch.MessageID = "dispatch"
		dispatch.Type = "TASK_DISPATCH"
		request := protocol.TaskDispatch{TaskID: "240000000000000199", Attempt: 1, HostID: fixture.hostID, CommandID: "uname", CatalogVersion: 1, Args: []string{}, CommandHash: runner.Hash(command), Deadline: time.Now().Add(time.Minute).UTC().Format(time.RFC3339Nano), RecoveryGeneration: fixture.generation}
		if err := writeFixtureFrame(ctx, socket, dispatch, request); err != nil {
			return taskExchangeProof{err: err}
		}
	}
	return collectTaskFrames(ctx, socket, base, fixture)
}

// collectTaskFrames 同步核对开始、输出及结果，同时维持真实心跳确认。
func collectTaskFrames(ctx context.Context, socket *websocket.Conn, base protocol.Envelope, fixture taskSessionFixture) taskExchangeProof {
	proof := taskExchangeProof{}
	chunks := make(map[int]string)
	for {
		frame := readFrame(ctx, socket)
		if frame.err != nil {
			proof.err = frame.err
			return proof
		}
		base.Sequence++
		base.MessageID = fmt.Sprintf("ack-%d-%d", fixture.epoch, base.Sequence)
		base.CorrelationID = &frame.envelope.MessageID
		switch frame.envelope.Type {
		case "HEARTBEAT":
			base.Type = "HEARTBEAT_ACK"
			if err := writeFixtureFrame(ctx, socket, base, protocol.HeartbeatAck{ReceivedAt: time.Now().UTC().Format(time.RFC3339Nano)}); err != nil {
				proof.err = err
				return proof
			}
		case "TASK_ACK":
			var ack protocol.TaskAck
			if json.Unmarshal(frame.envelope.Payload, &ack) != nil || ack.Status != "STARTED" || ack.PID == nil {
				proof.err = errors.New("task did not start")
				return proof
			}
			proof.pid = *ack.PID
		case "TASK_OUTPUT":
			var chunk protocol.TaskOutput
			if err := json.Unmarshal(frame.envelope.Payload, &chunk); err != nil {
				proof.err = err
				return proof
			}
			chunks[chunk.Index] = chunk.Text
		case "TASK_RESULT":
			if err := json.Unmarshal(frame.envelope.Payload, &proof.result); err != nil {
				proof.err = err
				return proof
			}
			proof.err = verifyTaskOutput(chunks, proof.result)
			if fixture.epoch == 2 && proof.err == nil {
				base.Type = "TASK_RESULT_ACK"
				proof.err = writeFixtureFrame(ctx, socket, base, protocol.TaskResultAck{TaskID: proof.result.TaskID, Attempt: proof.result.Attempt, CommandHash: proof.result.CommandHash, OutputHash: proof.result.OutputHash})
			}
			return proof
		default:
			proof.err = errors.New("unexpected task frame")
			return proof
		}
	}
}

// verifyTaskOutput 根据完整文本重算摘要，不以收到 TASK_RESULT 本身判断输出完整。
func verifyTaskOutput(chunks map[int]string, result protocol.TaskResult) error {
	var output strings.Builder
	for index := 0; index < result.OutputChunks; index++ {
		text, exists := chunks[index]
		if !exists {
			return errors.New("missing chunk")
		}
		output.WriteString(text)
	}
	digest := sha256.Sum256([]byte(output.String()))
	if len(chunks) != result.OutputChunks || output.Len() != result.OutputBytes || hex.EncodeToString(digest[:]) != result.OutputHash {
		return errors.New("output differs from final hash")
	}
	return nil
}
