package connection

import (
	"context"
	"encoding/json"
	"errors"
	"time"

	"github.com/coder/websocket"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
)

type session struct {
	client            *Client
	socket            *websocket.Conn
	epoch             uint64
	sequence          uint64
	receiveWindow     protocol.Window
	heartbeats        map[string]time.Time
	lastAck           time.Time
	heartbeatInterval time.Duration
}

type receivedFrame struct {
	envelope protocol.Envelope
	encoded  []byte
	err      error
}

func (client *Client) ready(ctx context.Context, socket *websocket.Conn) (*session, error) {
	readyContext, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	frame := readFrame(readyContext, socket)
	var ready protocol.Ready
	if frame.err != nil || frame.envelope.Type != "CONNECTION_READY" || frame.envelope.AgentID != client.Identity.AgentID || frame.envelope.ConnectionEpoch <= client.lastEpoch {
		return nil, errors.New("READY_INVALID")
	}
	if err := json.Unmarshal(frame.envelope.Payload, &ready); err != nil || ready.RecoveryGeneration != client.Identity.RecoveryGeneration {
		return nil, errors.New("READY_INVALID")
	}
	session := &session{client: client, socket: socket, epoch: frame.envelope.ConnectionEpoch, heartbeats: make(map[string]time.Time), lastAck: time.Now()}
	if err := session.receiveWindow.Accept(frame.envelope, frame.encoded); err != nil {
		return nil, err
	}
	client.lastEpoch = session.epoch
	return session, nil
}

func (session *session) run(ctx context.Context) error {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	frames := make(chan receivedFrame, 1)
	done := make(chan struct{})
	go readFrames(ctx, session.socket, frames, done)
	defer func() { cancel(); session.socket.CloseNow(); <-done }()
	if err := session.heartbeat(ctx); err != nil {
		return err
	}
	ticker := time.NewTicker(session.heartbeatInterval)
	defer ticker.Stop()
	return session.exchange(ctx, ticker.C, frames)
}

func (session *session) exchange(ctx context.Context, ticks <-chan time.Time, frames <-chan receivedFrame) error {
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-ticks:
			if time.Since(session.lastAck) >= 30*time.Second {
				return errors.New("HEARTBEAT_ACK_TIMEOUT")
			}
			if err := session.heartbeat(ctx); err != nil {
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

func (session *session) accept(ctx context.Context, frame receivedFrame) error {
	envelope := frame.envelope
	if envelope.AgentID != session.client.Identity.AgentID || envelope.ConnectionEpoch != session.epoch || session.receiveWindow.Accept(envelope, frame.encoded) != nil {
		return errors.New("FRAME_REJECTED")
	}
	switch envelope.Type {
	case "HEARTBEAT_ACK":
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
	default:
		return errors.New("FRAME_REJECTED")
	}
}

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

func (session *session) write(ctx context.Context, envelope protocol.Envelope) error {
	if err := protocol.Validate(envelope); err != nil {
		return err
	}
	encoded, err := json.Marshal(envelope)
	if err != nil || len(encoded) > protocol.MaxFrameBytes {
		return errors.New("CONNECTION_WRITE_FAILED")
	}
	writeContext, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	if session.socket.Write(writeContext, websocket.MessageText, encoded) != nil {
		return errors.New("CONNECTION_WRITE_FAILED")
	}
	return nil
}

func readFrame(ctx context.Context, socket *websocket.Conn) receivedFrame {
	messageType, encoded, err := socket.Read(ctx)
	if err != nil {
		return receivedFrame{err: errors.New("CONNECTION_READ_FAILED")}
	}
	if messageType != websocket.MessageText {
		return receivedFrame{err: errors.New("FRAME_REJECTED")}
	}
	envelope, err := protocol.Decode(encoded)
	if err != nil {
		return receivedFrame{err: errors.New("FRAME_REJECTED")}
	}
	return receivedFrame{envelope: envelope, encoded: encoded}
}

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
