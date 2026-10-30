package connection

import (
	"context"
	"encoding/json"
	"testing"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/metrics"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
)

// decodedAcknowledgementFrame 通过正式协议解码构造会话入站回执，避免绕过负载边界。
func decodedAcknowledgementFrame(t *testing.T, messageType, correlationID, payload string) receivedFrame {
	t.Helper()
	envelope := protocol.Envelope{ProtocolVersion: protocol.Version, MessageID: "ack-1", AgentID: fixtureIdentity().AgentID, ConnectionEpoch: 1, Sequence: 1, CorrelationID: &correlationID, Type: messageType, SentAt: "2026-10-26T01:02:03Z", Payload: json.RawMessage(payload)}
	encoded, err := json.Marshal(envelope)
	if err != nil {
		t.Fatal(err)
	}
	message, err := protocol.DecodeMessage(encoded)
	if err != nil {
		t.Fatal(err)
	}
	return receivedFrame{envelope: message.Envelope, metricAck: message.MetricAck, summaryAck: message.SummaryAck, encoded: encoded}
}

// TestTypedMetricAcknowledgementKeepsSessionBinding 验证复用类型化回执后仍拒绝跨批次点与重复确认。
func TestTypedMetricAcknowledgementKeepsSessionBinding(t *testing.T) {
	for _, fixture := range []struct {
		name, correlationID, payload string
		rejected, completed          bool
	}{
		{"stale-correlation", "old-batch", `{"points":[{"sampleId":"sample-1","status":"STORED"}]}`, false, false},
		{"unissued-point", "batch-1", `{"points":[{"sampleId":"sample-2","status":"STORED"}]}`, true, false},
		{"duplicate-point", "batch-1", `{"points":[{"sampleId":"sample-1","status":"STORED"},{"sampleId":"sample-1","status":"STORED"}]}`, true, false},
		{"matching-point", "batch-1", `{"points":[{"sampleId":"sample-1","status":"STORED"}]}`, false, true},
	} {
		t.Run(fixture.name, func(t *testing.T) {
			active := session{client: &Client{Identity: fixtureIdentity(), Metrics: &metrics.Runtime{}}, epoch: 1, metricPending: &metricFlight{messageID: "batch-1", sampleIDs: map[string]bool{"sample-1": true}}}
			frame := decodedAcknowledgementFrame(t, "METRICS_ACK", fixture.correlationID, fixture.payload)
			err := active.accept(context.Background(), frame)
			if (err != nil) != fixture.rejected || (active.metricPending == nil) != fixture.completed {
				t.Fatal("metric session association changed", err)
			}
			if err != nil && err.Error() != "FRAME_REJECTED" {
				t.Fatal("metric rejection failure code changed", err)
			}
		})
	}
}

// TestTypedSummaryAcknowledgementKeepsExactIdentity 验证摘要仍绑定已发送关联、代际与精确序号。
func TestTypedSummaryAcknowledgementKeepsExactIdentity(t *testing.T) {
	for _, fixture := range []struct {
		name, correlationID, payload string
		rejected, completed          bool
	}{
		{"stale-correlation", "old-summary", `{"spoolGeneration":"spool-1","lossSeq":1}`, false, false},
		{"wrong-generation", "summary-1", `{"spoolGeneration":"spool-2","lossSeq":1}`, true, false},
		{"wrong-sequence", "summary-1", `{"spoolGeneration":"spool-1","lossSeq":2}`, true, false},
		{"matching-summary", "summary-1", `{"spoolGeneration":"spool-1","lossSeq":1}`, false, true},
	} {
		t.Run(fixture.name, func(t *testing.T) {
			active := session{client: &Client{Identity: fixtureIdentity(), Metrics: &metrics.Runtime{}}, epoch: 1, summaryPending: &summaryFlight{messageID: "summary-1", generation: "spool-1", sequence: 1}}
			frame := decodedAcknowledgementFrame(t, "METRICS_DISCARD_ACK", fixture.correlationID, fixture.payload)
			err := active.accept(context.Background(), frame)
			if (err != nil) != fixture.rejected || (active.summaryPending == nil) != fixture.completed {
				t.Fatal("summary session association changed", err)
			}
			if err != nil && err.Error() != "FRAME_REJECTED" {
				t.Fatal("summary rejection failure code changed", err)
			}
		})
	}
}
