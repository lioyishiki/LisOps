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
	"github.com/lioyishiki/LisOps/lisops-agent/internal/identity"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/metrics"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
)

// TestRealWSSCatchupRetainsPartialRetryAndAdvancesDurableHead 验证真实持久缓冲及 WSS 追赶，终态头批不会因旧快照重发。
func TestRealWSSCatchupRetainsPartialRetryAndAdvancesDurableHead(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	enrolled := fixtureIdentity()
	spoolDirectory := t.TempDir()
	spool, err := metrics.OpenSpool(spoolDirectory)
	if err != nil {
		t.Fatal(err)
	}
	points := catchupPoints(t, enrolled.AgentID)
	if err := spool.Enqueue(points, time.Now()); err != nil {
		t.Fatal(err)
	}
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	runtime := &metrics.Runtime{Spool: spool, Logger: logger}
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
		socket.SetReadLimit(protocol.MaxFrameBytes)
		verified <- serveCatchup(ctx, socket, enrolled, points)
		_, _, _ = socket.Read(ctx)
	}))
	defer server.Close()
	client := Client{Endpoint: strings.Replace(server.URL, "https:", "wss:", 1) + "/agent/v1/connect", HTTPClient: server.Client(), Identity: enrolled, Basic: protocol.BasicInfo{Platform: "windows-amd64", Hostname: "catchup-fixture", AgentVersion: "0.5.0", Capabilities: []string{"BASIC_INFO", "HEARTBEAT", "METRICS"}}, Metrics: runtime, Logger: logger}
	connectionFinished := make(chan error, 1)
	go func() { connectionFinished <- client.run(ctx, 50*time.Millisecond) }()
	select {
	case err := <-verified:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("bounded catchup exchange timed out")
	}
	for snapshot := runtime.Outbound(); snapshot == nil || len(snapshot.Points) != 0; snapshot = runtime.Outbound() {
		select {
		case <-ctx.Done():
			t.Fatal("final acknowledgement was not persisted")
		case <-time.After(time.Millisecond):
		}
	}
	cancel()
	if err := <-connectionFinished; err != nil {
		t.Fatal(err)
	}
	if err := <-collectionFinished; err != nil {
		t.Fatal(err)
	}
	reopened, err := metrics.OpenSpool(spoolDirectory)
	if err != nil {
		t.Fatal(err)
	}
	if retained, err := reopened.Pending(time.Now()); err != nil || len(retained) != 0 {
		t.Fatal("confirmed catchup payload survived restart", err)
	}
}

// catchupPoints 构造二十系列、十五秒间隔的五分钟持久积压，数值带小数且身份始终固定。
func catchupPoints(t *testing.T, agentID string) []metrics.Point {
	t.Helper()
	points := make([]metrics.Point, 0, 400)
	now := time.Now()
	for round := 0; round < 20; round++ {
		collected := now.Add(time.Duration(round-20) * 15 * time.Second)
		for _, definition := range metrics.Catalog()[:20] {
			semantic := strings.TrimSuffix(strings.TrimPrefix(definition.Name, "lisops_host_"), "_v1")
			observation := metrics.Gauge(semantic, 37.202400800266756)
			observation.Alias = "fixture"
			point, err := metrics.Bind(observation, map[string]string{"host_id": "00000000-0000-4000-8000-0000000000ab", "agent_id": agentID}, collected.UnixMilli())
			if err != nil {
				t.Fatal(err)
			}
			point.SampleAgeMs = now.Sub(collected).Milliseconds()
			points = append(points, point)
		}
	}
	return points
}

// serveCatchup 对首批二十点暂缓一次，并要求后续批次只包含未终结点且心跳持续推进。
func serveCatchup(ctx context.Context, socket *websocket.Conn, enrolled identity.Identity, points []metrics.Point) error {
	expected := make(map[string]metrics.Point, len(points))
	for _, point := range points {
		expected[point.SampleID] = point
	}
	sequence := uint64(1)
	base := protocol.Envelope{ProtocolVersion: 1, MessageID: "ready", AgentID: enrolled.AgentID, ConnectionEpoch: 1, Sequence: sequence, Type: "CONNECTION_READY", SentAt: time.Now().UTC().Format(time.RFC3339Nano)}
	if err := writeFixtureFrame(ctx, socket, base, protocol.Ready{HeartbeatSeconds: 10, RecoveryGeneration: enrolled.RecoveryGeneration}); err != nil {
		return err
	}
	confirmed := make(map[string]bool, len(points))
	batchCount, heartbeats := 0, 0
	for len(confirmed) < len(expected) {
		frame := readFrame(ctx, socket)
		if frame.err != nil {
			return frame.err
		}
		sequence++
		ack := base
		ack.Sequence, ack.MessageID, ack.CorrelationID = sequence, "ack-"+frame.envelope.MessageID, &frame.envelope.MessageID
		if frame.envelope.Type == "HEARTBEAT" {
			heartbeats++
			ack.Type = "HEARTBEAT_ACK"
			if err := writeFixtureFrame(ctx, socket, ack, protocol.HeartbeatAck{ReceivedAt: time.Now().UTC().Format(time.RFC3339Nano)}); err != nil {
				return err
			}
			continue
		}
		if frame.envelope.Type != "METRICS_BATCH" || len(frame.encoded) > protocol.MaxFrameBytes {
			return errors.New("unexpected catchup frame")
		}
		var batch metrics.Batch
		if json.Unmarshal(frame.envelope.Payload, &batch) != nil || len(batch.Samples) == 0 || len(batch.Samples) > 200 {
			return errors.New("catchup batch exceeded bounded size")
		}
		acks := make([]protocol.PointAck, 0, len(batch.Samples))
		for index, point := range batch.Samples {
			original, exists := expected[point.SampleID]
			if !exists || confirmed[point.SampleID] || point.CollectedAt != original.CollectedAt || point.Value == nil || *point.Value != *original.Value || point.SampleAgeMs < original.SampleAgeMs {
				return errors.New("catchup changed a sample or repeated an already confirmed head")
			}
			status := "STORED"
			if batchCount == 0 && index < 20 {
				status = "RETRY"
			} else {
				confirmed[point.SampleID] = true
			}
			acks = append(acks, protocol.PointAck{SampleID: point.SampleID, Status: status, Reason: "FIXTURE"})
		}
		batchCount++
		ack.Type = "METRICS_ACK"
		if err := writeFixtureFrame(ctx, socket, ack, protocol.MetricAck{Points: acks}); err != nil {
			return err
		}
	}
	if heartbeats < 3 || batchCount != 3 {
		return errors.New("catchup did not preserve heartbeat or partial retry accounting")
	}
	return nil
}
