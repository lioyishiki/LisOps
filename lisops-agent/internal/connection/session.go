package connection

import (
	"context"
	"encoding/json"
	"errors"
	"time"

	"github.com/coder/websocket"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
)

// session 保存单次已鉴权连接的代次、收发序列、去重窗口与待确认心跳。
type session struct {
	client            *Client
	socket            *websocket.Conn
	epoch             uint64
	sequence          uint64
	receiveWindow     protocol.Window
	heartbeats        map[string]time.Time
	lastAck           time.Time
	heartbeatInterval time.Duration
	metricPending     *metricFlight
	summaryPending    *summaryFlight
	evidenceResults   chan evidenceResult
	evidenceBusy      bool
	taskFlights       map[string]*taskFlight
}

// receivedFrame 在读取协程和会话循环之间传递解码信封、原始字节或固定失败原因。
type receivedFrame struct {
	envelope   protocol.Envelope
	metricAck  *protocol.MetricAck
	summaryAck *protocol.SummaryAck
	encoded    []byte
	err        error
}

// ready 校验 READY 的身份、恢复代际和递增连接代次，拒绝旧连接上下文。
func (client *Client) ready(ctx context.Context, socket *websocket.Conn) (*session, error) {
	readyContext, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	frame := readFrame(readyContext, socket)
	var ready protocol.Ready
	// 代次必须高于本客户端已确认值，避免重连时接受迟到的旧 READY。
	if frame.err != nil || frame.envelope.Type != "CONNECTION_READY" || frame.envelope.AgentID != client.Identity.AgentID || frame.envelope.ConnectionEpoch <= client.lastEpoch {
		return nil, errors.New("READY_INVALID")
	}
	if err := json.Unmarshal(frame.envelope.Payload, &ready); err != nil || ready.RecoveryGeneration != client.Identity.RecoveryGeneration {
		return nil, errors.New("READY_INVALID")
	}
	session := &session{client: client, socket: socket, epoch: frame.envelope.ConnectionEpoch, heartbeats: make(map[string]time.Time), lastAck: time.Now(), evidenceResults: make(chan evidenceResult, 1)}
	if err := session.receiveWindow.Accept(frame.envelope, frame.encoded); err != nil {
		return nil, err
	}
	client.lastEpoch = session.epoch
	return session, nil
}

// run 启动会话读取与心跳，退出时取消读取、关闭 socket 并等待协程释放。
func (session *session) run(ctx context.Context) error {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	frames := make(chan receivedFrame, 1)
	done := make(chan struct{})
	go readFrames(ctx, session.socket, frames, done)
	// 先取消并关闭 socket 才等待读取协程，避免退出时读操作一直阻塞。
	defer func() { cancel(); session.socket.CloseNow(); <-done }()
	if err := session.heartbeat(ctx); err != nil {
		return err
	}
	ticker := time.NewTicker(session.heartbeatInterval)
	defer ticker.Stop()
	return session.exchange(ctx, ticker.C, frames)
}

// exchange 串行处理定时心跳与入站帧，三十秒无有效确认时结束会话并交由上层重连。
func (session *session) exchange(ctx context.Context, ticks <-chan time.Time, frames <-chan receivedFrame) error {
	upload := time.NewTicker(250 * time.Millisecond)
	defer upload.Stop()
	for {
		// 低优先级补传前先消费已到期心跳，采集与证据读取均不占用此循环。
		select {
		case <-ticks:
			if err := session.maintainHeartbeat(ctx); err != nil {
				return err
			}
		default:
		}
		select {
		case <-ctx.Done():
			return nil
		case <-ticks:
			if err := session.maintainHeartbeat(ctx); err != nil {
				return err
			}
		case <-upload.C:
			if err := session.flushObservations(ctx); err != nil {
				return err
			}
		case completed := <-session.evidenceResults:
			session.evidenceBusy = false
			if err := session.sendEvidence(ctx, completed); err != nil {
				return err
			}
		case frame := <-frames:
			if frame.err != nil {
				return frame.err
			}
			if err := session.accept(ctx, frame); err != nil {
				return err
			}
		}
	}
}

// accept 校验当前身份、连接代次与防重放窗口，再处理心跳确认或关联探测响应。
func (session *session) accept(ctx context.Context, frame receivedFrame) error {
	envelope := frame.envelope
	if envelope.AgentID != session.client.Identity.AgentID || envelope.ConnectionEpoch != session.epoch || session.receiveWindow.Accept(envelope, frame.encoded) != nil {
		return errors.New("FRAME_REJECTED")
	}
	switch envelope.Type {
	case "HEARTBEAT_ACK":
		// 协议校验已保证关联 ID 非空；只有本会话实际发出的心跳才能续期。
		if _, exists := session.heartbeats[*envelope.CorrelationID]; !exists {
			return errors.New("FRAME_REJECTED")
		}
		delete(session.heartbeats, *envelope.CorrelationID)
		session.client.Statistics.acknowledged.Add(1)
		session.lastAck = time.Now()
		return nil
	case "PROBE_REQUEST":
		var probe protocol.ProbeRequest
		if err := json.Unmarshal(envelope.Payload, &probe); err != nil {
			return errors.New("FRAME_REJECTED")
		}
		_, err := session.send(ctx, "PROBE_RESPONSE", &envelope.MessageID, protocol.ProbeResponse{BasicInfo: session.client.Basic, Nonce: probe.Nonce})
		return err
	case "METRICS_ACK":
		return session.acceptMetricAck(envelope, *frame.metricAck)
	case "METRICS_DISCARD_ACK":
		return session.acceptSummaryAck(envelope, *frame.summaryAck)
	case "EVIDENCE_REQUEST":
		return session.startEvidence(ctx, envelope)
	case "TASK_DISPATCH":
		return session.startExecution(ctx, envelope)
	case "TASK_CANCEL":
		return session.cancelExecution(ctx, envelope)
	case "TASK_RESULT_ACK":
		return session.acceptTaskResultAck(envelope)
	default:
		return errors.New("FRAME_REJECTED")
	}
}

// heartbeat 清理过期确认记录，发送基础信息并登记消息 ID 供后续 ACK 关联。
func (session *session) heartbeat(ctx context.Context) error {
	for messageID, sentAt := range session.heartbeats {
		if time.Since(sentAt) >= 30*time.Second {
			delete(session.heartbeats, messageID)
		}
	}
	messageID, err := session.send(ctx, "HEARTBEAT", nil, session.client.Basic)
	if err == nil {
		session.heartbeats[messageID] = time.Now()
		session.client.Statistics.sent.Add(1)
	}
	return err
}

// send 生成随机消息 ID 和递增序列，将类型化负载封装为当前连接消息。
func (session *session) send(ctx context.Context, messageType string, correlationID *string, payload any) (string, error) {
	messageID, err := protocol.NewMessageID()
	if err != nil || session.sequence >= protocol.MaxSafeInteger {
		return "", errors.New("CONNECTION_WRITE_FAILED")
	}
	session.sequence++
	encodedPayload, err := json.Marshal(payload)
	if err != nil {
		return "", err
	}
	envelope := protocol.Envelope{ProtocolVersion: protocol.Version, MessageID: messageID, AgentID: session.client.Identity.AgentID, ConnectionEpoch: session.epoch, Sequence: session.sequence, CorrelationID: correlationID, Type: messageType, SentAt: time.Now().UTC().Format(time.RFC3339Nano), Payload: encodedPayload}
	return messageID, session.write(ctx, envelope)
}

// write 校验完整帧大小，心跳限时五秒，补传和证据限时一秒以保护心跳调度。
func (session *session) write(ctx context.Context, envelope protocol.Envelope) error {
	if err := protocol.Validate(envelope); err != nil {
		return err
	}
	encoded, err := json.Marshal(envelope)
	if err != nil || len(encoded) > protocol.MaxFrameBytes {
		return errors.New("CONNECTION_WRITE_FAILED")
	}
	deadline := 5 * time.Second
	if envelope.Type == "METRICS_BATCH" || envelope.Type == "METRICS_DISCARD" || envelope.Type == "EVIDENCE_RESPONSE" || envelope.Type == "TASK_OUTPUT" || envelope.Type == "TASK_RESULT" || envelope.Type == "TASK_ACK" {
		deadline = time.Second
	}
	writeContext, cancel := context.WithTimeout(ctx, deadline)
	defer cancel()
	if session.socket.Write(writeContext, websocket.MessageText, encoded) != nil {
		return errors.New("CONNECTION_WRITE_FAILED")
	}
	return nil
}

// readFrame 读取完整文本消息并严格解码，将网络或协议错误转换为固定失败码。
func readFrame(ctx context.Context, socket *websocket.Conn) receivedFrame {
	messageType, encoded, err := socket.Read(ctx)
	if err != nil {
		return receivedFrame{err: errors.New("CONNECTION_READ_FAILED")}
	}
	if messageType != websocket.MessageText {
		return receivedFrame{err: errors.New("FRAME_REJECTED")}
	}
	message, err := protocol.DecodeMessage(encoded)
	if err != nil {
		return receivedFrame{err: errors.New("FRAME_REJECTED")}
	}
	return receivedFrame{envelope: message.Envelope, metricAck: message.MetricAck, summaryAck: message.SummaryAck, encoded: encoded}
}

// readFrames 持续读取会话帧，通过可取消通道交给会话循环；读取失败后停止。
func readFrames(ctx context.Context, socket *websocket.Conn, frames chan<- receivedFrame, done chan<- struct{}) {
	defer close(done)
	for ctx.Err() == nil {
		frame := readFrame(ctx, socket)
		select {
		case frames <- frame:
		case <-ctx.Done():
			return
		}
		if frame.err != nil {
			return
		}
	}
}
