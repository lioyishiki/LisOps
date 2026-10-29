package connection

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/evidence"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/metrics"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
)

// TestRealWSSEvidenceDoesNotBlockTelemetry 验证真实 TLS 会话在共享半秒进程采样期间仍交换心跳和指标。
func TestRealWSSEvidenceDoesNotBlockTelemetry(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	enrolled := fixtureIdentity()
	spool, err := metrics.OpenSpool(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	point, err := metrics.Bind(metrics.Gauge("memory_total_bytes", 1024), map[string]string{"host_id": "00000000-0000-4000-8000-0000000000ab", "agent_id": enrolled.AgentID}, time.Now().UnixMilli())
	if err != nil {
		t.Fatal(err)
	}
	if err := spool.Enqueue([]metrics.Point{point}, time.Now()); err != nil {
		t.Fatal(err)
	}
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	runtime := &metrics.Runtime{Spool: spool, HostID: "00000000-0000-4000-8000-0000000000ab", AgentID: enrolled.AgentID, Logger: logger}
	collectionFinished := make(chan error, 1)
	go func() { collectionFinished <- runtime.Run(ctx) }()
	verified := make(chan error, 1)
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
		socket, err := websocket.Accept(w, request, nil)
		if err != nil {
			verified <- err
			return
		}
		defer socket.CloseNow()
		verified <- exchangeEvidenceAndTelemetry(ctx, socket, enrolled.AgentID, enrolled.RecoveryGeneration)
	}))
	defer server.Close()
	client := Client{Endpoint: strings.Replace(server.URL, "https:", "wss:", 1) + "/agent/v1/connect", HTTPClient: server.Client(), Identity: enrolled, HostID: "00000000-0000-4000-8000-0000000000ab", Basic: protocol.BasicInfo{Platform: "windows-amd64", Hostname: "fixture", AgentVersion: "0.5.0", Capabilities: []string{"BASIC_INFO", "HEARTBEAT", "METRICS", "PROCESS_SNAPSHOT"}}, Metrics: runtime, Evidence: &evidence.Dispatcher{}, Logger: logger}
	finished := make(chan error, 1)
	go func() { finished <- client.run(ctx, 50*time.Millisecond) }()
	select {
	case err := <-verified:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("telemetry/evidence exchange timed out")
	}
	cancel()
	if err := <-finished; err != nil {
		t.Fatal(err)
	}
	if err := <-collectionFinished; err != nil {
		t.Fatal(err)
	}
}

// exchangeEvidenceAndTelemetry 以真实 WSS 帧断言证据等待期间的业务关联与独立心跳。
func exchangeEvidenceAndTelemetry(ctx context.Context, socket *websocket.Conn, agentID, generation string) error {
	sequence := uint64(1)
	base := protocol.Envelope{ProtocolVersion: 1, MessageID: "ready", AgentID: agentID, ConnectionEpoch: 1, Sequence: sequence, Type: "CONNECTION_READY", SentAt: time.Now().UTC().Format(time.RFC3339Nano)}
	if err := writeFixtureFrame(ctx, socket, base, protocol.Ready{HeartbeatSeconds: 10, RecoveryGeneration: generation}); err != nil {
		return err
	}
	initial := readFrame(ctx, socket)
	if initial.err != nil || initial.envelope.Type != "HEARTBEAT" {
		return errors.New("initial heartbeat missing")
	}
	sequence++
	ack := base
	ack.Sequence, ack.MessageID, ack.Type, ack.CorrelationID = sequence, "initial-ack", "HEARTBEAT_ACK", &initial.envelope.MessageID
	if err := writeFixtureFrame(ctx, socket, ack, protocol.HeartbeatAck{ReceivedAt: time.Now().UTC().Format(time.RFC3339Nano)}); err != nil {
		return err
	}
	sequence++
	request := base
	request.Sequence, request.MessageID, request.Type = sequence, "00000000-0000-4000-8000-000000000099", "EVIDENCE_REQUEST"
	payload := evidence.Request{HostID: "00000000-0000-4000-8000-0000000000ab", AgentID: agentID, ConnectionEpoch: 1, CorrelationID: request.MessageID, EvidenceType: "PROCESS_SNAPSHOT", Deadline: time.Now().Add(2 * time.Second).UTC().Format(time.RFC3339Nano), Authorization: evidence.Authorization{UserID: "user-1", HostID: "00000000-0000-4000-8000-0000000000ab", Action: "evidence:read", RecoveryGeneration: generation, PermissionVersion: 0, PolicyVersion: "evidence-v1"}, Parameters: evidence.Parameters{Limit: 100}}
	if err := writeFixtureFrame(ctx, socket, request, payload); err != nil {
		return err
	}
	heartbeats, metricSeen := 0, false
	for {
		frame := readFrame(ctx, socket)
		if frame.err != nil {
			return frame.err
		}
		sequence++
		ack = base
		ack.Sequence, ack.MessageID, ack.CorrelationID = sequence, "ack-"+frame.envelope.MessageID, &frame.envelope.MessageID
		switch frame.envelope.Type {
		case "HEARTBEAT":
			heartbeats++
			ack.Type = "HEARTBEAT_ACK"
			if err := writeFixtureFrame(ctx, socket, ack, protocol.HeartbeatAck{ReceivedAt: time.Now().UTC().Format(time.RFC3339Nano)}); err != nil {
				return err
			}
		case "METRICS_BATCH":
			metricSeen = true
			var batch metrics.Batch
			if json.Unmarshal(frame.envelope.Payload, &batch) != nil || len(batch.Samples) != 1 {
				return errors.New("metric batch missing")
			}
			ack.Type = "METRICS_ACK"
			if err := writeFixtureFrame(ctx, socket, ack, protocol.MetricAck{Points: []protocol.PointAck{{SampleID: batch.Samples[0].SampleID, Status: "STORED", Reason: "COMMITTED"}}}); err != nil {
				return err
			}
		case "EVIDENCE_RESPONSE":
			var response evidence.Response
			if json.Unmarshal(frame.envelope.Payload, &response) != nil || response.Status != "AVAILABLE" || frame.envelope.CorrelationID == nil || *frame.envelope.CorrelationID != request.MessageID || heartbeats < 3 || !metricSeen {
				return errors.New("evidence blocked heartbeat/metric or correlation failed")
			}
			return nil
		default:
			return errors.New("unexpected telemetry frame")
		}
	}
}

// writeFixtureFrame 只为测试服务端编码真实协议帧，TLS 校验沿用 httptest 信任根。
func writeFixtureFrame(ctx context.Context, socket *websocket.Conn, envelope protocol.Envelope, payload any) error {
	encoded, err := json.Marshal(payload)
	if err != nil {
		return err
	}
	envelope.Payload = encoded
	frame, err := json.Marshal(envelope)
	if err != nil {
		return err
	}
	return socket.Write(ctx, websocket.MessageText, frame)
}
