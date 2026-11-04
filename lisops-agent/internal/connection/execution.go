package connection

import (
	"context"
	"errors"
	"strconv"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/execution"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

// taskFlight 仅保存当前连接的重放位置，完整输出与确认状态始终属于持久账本。
type taskFlight struct {
	next      int
	startedAt time.Time
	resultAt  time.Time
}

// startExecution 将可信当前会话的派发交给独立执行器，网络循环不等待进程结束。
func (session *session) startExecution(ctx context.Context, envelope protocol.Envelope) error {
	if session.client.Execution == nil {
		return errors.New("EXECUTION_UNAVAILABLE")
	}
	var request protocol.TaskDispatch
	if strictjson.Decode(envelope.Payload, &request) != nil {
		return errors.New("FRAME_REJECTED")
	}
	if ack := session.client.Execution.Submit(request); ack != nil {
		_, err := session.send(ctx, "TASK_ACK", &envelope.MessageID, *ack)
		return err
	}
	return nil
}

// cancelExecution 只发送取消请求，实际终态须等待整个进程组终止后的持久结果。
func (session *session) cancelExecution(ctx context.Context, envelope protocol.Envelope) error {
	if session.client.Execution == nil {
		return errors.New("EXECUTION_UNAVAILABLE")
	}
	var request protocol.TaskCancel
	if strictjson.Decode(envelope.Payload, &request) != nil {
		return errors.New("FRAME_REJECTED")
	}
	if ack := session.client.Execution.Cancel(request); ack != nil {
		_, err := session.send(ctx, "TASK_ACK", &envelope.MessageID, *ack)
		return err
	}
	return nil
}

// acceptTaskResultAck 在当前身份及连接窗口校验后交给持久账本核对摘要。
func (session *session) acceptTaskResultAck(envelope protocol.Envelope) error {
	if session.client.Execution == nil {
		return errors.New("EXECUTION_UNAVAILABLE")
	}
	var ack protocol.TaskResultAck
	if strictjson.Decode(envelope.Payload, &ack) != nil {
		return errors.New("FRAME_REJECTED")
	}
	if err := session.client.Execution.Acknowledge(ack); err != nil {
		return err
	}
	delete(session.taskFlights, taskKey(ack.TaskID, ack.Attempt))
	return nil
}

// flushTasks 每个采样 tick 最多发送一帧，限制大输出补传对正式心跳的影响。
func (session *session) flushTasks(ctx context.Context) error {
	if session.client.Execution == nil {
		return nil
	}
	records, err := session.client.Execution.Pending()
	if err != nil {
		return err
	}
	if session.taskFlights == nil {
		session.taskFlights = make(map[string]*taskFlight)
	}
	for _, record := range records {
		key := taskKey(record.Request.TaskID, record.Request.Attempt)
		flight := session.taskFlights[key]
		if flight == nil {
			flight = &taskFlight{}
			session.taskFlights[key] = flight
		}
		sent, err := session.sendTaskRecord(ctx, record, flight)
		if err != nil || sent {
			return err
		}
	}
	return nil
}

// sendTaskRecord 优先交付真实开始确认，输出齐后再发送最终摘要，未确认十秒后重放。
func (session *session) sendTaskRecord(ctx context.Context, record execution.Record, flight *taskFlight) (bool, error) {
	now := time.Now()
	correlation := taskKey(record.Request.TaskID, record.Request.Attempt)
	if record.Started != nil && record.State != "UNKNOWN" && flight.startedAt.IsZero() {
		_, err := session.send(ctx, "TASK_ACK", &correlation, execution.StartedAck(record))
		if err == nil {
			flight.startedAt = now
		}
		return true, err
	}
	if record.Outcome == nil {
		return false, nil
	}
	if !flight.resultAt.IsZero() {
		if now.Sub(flight.resultAt) < 10*time.Second {
			return false, nil
		}
		flight.resultAt = time.Time{}
		flight.next = 0
	}
	return session.sendTaskOutputOrResult(ctx, record, flight)
}

// sendTaskOutputOrResult 发送已持久分块或最终证据，只有控制面确认才停止待发。
func (session *session) sendTaskOutputOrResult(ctx context.Context, record execution.Record, flight *taskFlight) (bool, error) {
	correlation := taskKey(record.Request.TaskID, record.Request.Attempt)
	if flight.next < len(record.Outcome.Output.Chunks) {
		_, err := session.send(ctx, "TASK_OUTPUT", &correlation, execution.OutputChunk(record, flight.next))
		if err == nil {
			flight.next++
		}
		return true, err
	}
	_, err := session.send(ctx, "TASK_RESULT", &correlation, execution.Result(record))
	if err == nil {
		flight.resultAt = time.Now()
	}
	return true, err
}

// taskKey 的执行次数来自已验证协议，避免跨 attempt 混用发送游标。
func taskKey(taskID string, attempt int) string { return taskID + ":" + strconv.Itoa(attempt) }
