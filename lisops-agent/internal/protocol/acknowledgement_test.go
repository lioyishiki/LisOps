package protocol

import (
	"encoding/json"
	"testing"
)

// acknowledgementFixture 构造拥有完整信封与关联标识的回执，供传输模型回归使用。
func acknowledgementFixture(t *testing.T, messageType, payload string) []byte {
	t.Helper()
	envelope, err := Decode(heartbeatFixture())
	if err != nil {
		t.Fatal(err)
	}
	correlationID := "pending-batch"
	envelope.Type, envelope.CorrelationID, envelope.Payload = messageType, &correlationID, json.RawMessage(payload)
	encoded, err := json.Marshal(envelope)
	if err != nil {
		t.Fatal(err)
	}
	return encoded
}

// TestDecodedAcknowledgementsRetainTypedPayload 验证严格校验成功的两类回执可直接用于会话关联。
func TestDecodedAcknowledgementsRetainTypedPayload(t *testing.T) {
	metric, err := DecodeMessage(acknowledgementFixture(t, "METRICS_ACK", `{"points":[{"sampleId":"sample-1","status":"RETRY","reason":"BUSY"}]}`))
	if err != nil || metric.MetricAck == nil || metric.SummaryAck != nil {
		t.Fatal("metric acknowledgement type missing", err)
	}
	points := metric.MetricAck.Points
	if len(points) != 1 || points[0] != (PointAck{SampleID: "sample-1", Status: "RETRY", Reason: "BUSY"}) {
		t.Fatal("metric acknowledgement fields changed")
	}
	summary, err := DecodeMessage(acknowledgementFixture(t, "METRICS_DISCARD_ACK", `{"spoolGeneration":"spool-1","lossSeq":9007199254740991}`))
	if err != nil || summary.SummaryAck == nil || summary.MetricAck != nil {
		t.Fatal("summary acknowledgement type missing", err)
	}
	if *summary.SummaryAck != (SummaryAck{SpoolGeneration: "spool-1", LossSeq: MaxSafeInteger}) {
		t.Fatal("summary acknowledgement fields changed")
	}
}

// TestDecodedAcknowledgementsPreserveStrictFailures 验证统一模型仍拒绝坏字段、非法回执和不安全整数。
func TestDecodedAcknowledgementsPreserveStrictFailures(t *testing.T) {
	for _, fixture := range []struct {
		name, messageType, payload, failure string
	}{
		{"empty-points", "METRICS_ACK", `{"points":[]}`, "INVALID_METRICS_ACK"},
		{"bad-status", "METRICS_ACK", `{"points":[{"sampleId":"sample-1","status":"SUCCESS"}]}`, "INVALID_METRICS_ACK"},
		{"unknown-point-field", "METRICS_ACK", `{"points":[{"sampleId":"sample-1","status":"STORED","extra":1}]}`, "INVALID_METRICS_ACK"},
		{"wrong-case", "METRICS_ACK", `{"Points":[{"sampleId":"sample-1","status":"STORED"}]}`, "INVALID_METRICS_ACK"},
		{"duplicate-field", "METRICS_ACK", `{"points":[],"points":[]}`, "INVALID_JSON"},
		{"zero-sequence", "METRICS_DISCARD_ACK", `{"spoolGeneration":"spool-1","lossSeq":0}`, "INVALID_DISCARD_ACK"},
		{"unsafe-sequence", "METRICS_DISCARD_ACK", `{"spoolGeneration":"spool-1","lossSeq":9007199254740992}`, "INVALID_DISCARD_ACK"},
		{"unknown-summary-field", "METRICS_DISCARD_ACK", `{"spoolGeneration":"spool-1","lossSeq":1,"extra":1}`, "INVALID_DISCARD_ACK"},
	} {
		t.Run(fixture.name, func(t *testing.T) {
			_, err := DecodeMessage(acknowledgementFixture(t, fixture.messageType, fixture.payload))
			if err == nil || err.Error() != fixture.failure {
				t.Fatal("strict acknowledgement failure changed", err)
			}
		})
	}
}

// TestMetricAcknowledgementCountAndCorrelationBoundary 验证二百点上限与回执必须关联请求的约束保持不变。
func TestMetricAcknowledgementCountAndCorrelationBoundary(t *testing.T) {
	for _, count := range []int{200, 201} {
		points := make([]PointAck, count)
		for index := range points {
			points[index] = PointAck{SampleID: "sample-1", Status: "STORED"}
		}
		payload, err := json.Marshal(MetricAck{Points: points})
		if err != nil {
			t.Fatal(err)
		}
		encoded := acknowledgementFixture(t, "METRICS_ACK", string(payload))
		if _, err := DecodeMessage(encoded); (err != nil) != (count > 200) {
			t.Fatal("metric acknowledgement count boundary changed", count, err)
		}
	}
	for _, messageType := range []string{"METRICS_ACK", "METRICS_DISCARD_ACK"} {
		payload := `{"points":[{"sampleId":"sample-1","status":"STORED"}]}`
		if messageType == "METRICS_DISCARD_ACK" {
			payload = `{"spoolGeneration":"spool-1","lossSeq":1}`
		}
		envelope, err := Decode(acknowledgementFixture(t, messageType, payload))
		if err != nil {
			t.Fatal(err)
		}
		envelope.CorrelationID = nil
		if err := Validate(envelope); err == nil {
			t.Fatal("uncorrelated acknowledgement accepted", messageType)
		}
	}
}
