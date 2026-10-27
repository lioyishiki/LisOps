package connection

import (
	"context"
	"encoding/json"
	"errors"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/evidence"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/metrics"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

// metricFlight 绑定当前批次消息和实际发出的稳定点，拒绝伪造或跨批次回执。
type metricFlight struct {
	messageID string
	sampleIDs map[string]bool
	sentAt    time.Time
}

// summaryFlight 将摘要接收回执绑定到当前发送代次与精确序号。
type summaryFlight struct {
	messageID  string
	generation string
	sequence   uint64
	sentAt     time.Time
}

// evidenceResult 跨协程返回只读结果，只有会话循环有权写入 WSS。
type evidenceResult struct {
	correlationID string
	deadline      time.Time
	response      evidence.Response
}

// maintainHeartbeat 优先检查心跳租约再发送正式周期心跳，不借指标确认续期。
func (session *session) maintainHeartbeat(ctx context.Context) error {
	if time.Since(session.lastAck) >= 30*time.Second {
		return errors.New("HEARTBEAT_ACK_TIMEOUT")
	}
	return session.heartbeat(ctx)
}

// flushObservations 仅读取内存视图，串行发送有限批次且不等待采集或磁盘。
func (session *session) flushObservations(ctx context.Context) error {
	if session.client.Metrics == nil {
		return nil
	}
	now := time.Now()
	if session.metricPending != nil && now.Sub(session.metricPending.sentAt) >= 10*time.Second {
		session.metricPending = nil
	}
	if session.summaryPending != nil && now.Sub(session.summaryPending.sentAt) >= 10*time.Second {
		session.summaryPending = nil
	}
	snapshot := session.client.Metrics.Outbound()
	if snapshot == nil {
		return nil
	}
	if session.metricPending == nil && len(snapshot.Points) > 0 {
		if err := session.sendMetrics(ctx, snapshot); err != nil {
			return err
		}
	}
	if session.summaryPending == nil && len(snapshot.Summaries) > 0 {
		summary := snapshot.Summaries[0]
		messageID, err := session.send(ctx, "METRICS_DISCARD", nil, summary)
		if err != nil {
			return err
		}
		session.summaryPending = &summaryFlight{messageID: messageID, generation: summary.SpoolGeneration, sequence: summary.LossSeq, sentAt: now}
	}
	return nil
}

// sendMetrics 先核对完整信封预算，再保持每个点原有样本身份和值。
func (session *session) sendMetrics(ctx context.Context, snapshot *metrics.Outbound) error {
	points := append([]metrics.Point(nil), snapshot.Points...)
	age := time.Since(snapshot.PreparedAt).Milliseconds()
	for index := range points {
		if age > 0 {
			points[index].SampleAgeMs += age
		}
	}
	for len(points) > 0 && !session.batchFits(metrics.Batch{Samples: points}) {
		points = points[:len(points)-1]
	}
	if len(points) == 0 {
		return errors.New("METRIC_FRAME_TOO_LARGE")
	}
	messageID, err := session.send(ctx, "METRICS_BATCH", nil, metrics.Batch{Samples: points})
	if err != nil {
		return err
	}
	identifiers := make(map[string]bool, len(points))
	for _, point := range points {
		identifiers[point.SampleID] = true
	}
	session.metricPending = &metricFlight{messageID: messageID, sampleIDs: identifiers, sentAt: time.Now()}
	return nil
}

// batchFits 用最大合法信封字段预留开销，最终 write 仍按实际完整帧再限长。
func (session *session) batchFits(batch metrics.Batch) bool {
	payload, err := json.Marshal(batch)
	if err != nil {
		return false
	}
	envelope := protocol.Envelope{ProtocolVersion: protocol.Version, MessageID: "ffffffffffffffffffffffffffffffff", AgentID: session.client.Identity.AgentID, ConnectionEpoch: protocol.MaxSafeInteger, Sequence: protocol.MaxSafeInteger, Type: "METRICS_BATCH", SentAt: "9999-12-31T23:59:59.999999999Z", Payload: payload}
	encoded, err := json.Marshal(envelope)
	return err == nil && len(encoded) <= protocol.MaxFrameBytes
}

// acceptMetricAck 只接受实际发出点的单次关联回执，丢失或 RETRY 点仍在持久队列。
func (session *session) acceptMetricAck(envelope protocol.Envelope) error {
	if session.client.Metrics == nil || envelope.CorrelationID == nil {
		return errors.New("FRAME_REJECTED")
	}
	pending := session.metricPending
	if pending == nil || *envelope.CorrelationID != pending.messageID {
		return nil
	}
	var ack metrics.Ack
	if strictjson.Decode(envelope.Payload, &ack) != nil || len(ack.Points) == 0 {
		return errors.New("FRAME_REJECTED")
	}
	seen := make(map[string]bool)
	for _, point := range ack.Points {
		if !pending.sampleIDs[point.SampleID] || seen[point.SampleID] {
			return errors.New("FRAME_REJECTED")
		}
		seen[point.SampleID] = true
	}
	if err := session.client.Metrics.QueueAck(ack); err != nil {
		return err
	}
	session.metricPending = nil
	return nil
}

// acceptSummaryAck 只接受相同代际和序号的摘要接收，不调用任何逐点确认路径。
func (session *session) acceptSummaryAck(envelope protocol.Envelope) error {
	if session.client.Metrics == nil || envelope.CorrelationID == nil {
		return errors.New("FRAME_REJECTED")
	}
	pending := session.summaryPending
	if pending == nil || *envelope.CorrelationID != pending.messageID {
		return nil
	}
	var ack metrics.SummaryAck
	if strictjson.Decode(envelope.Payload, &ack) != nil || ack.SpoolGeneration != pending.generation || ack.LossSeq != pending.sequence {
		return errors.New("FRAME_REJECTED")
	}
	if err := session.client.Metrics.QueueSummaryAck(ack); err != nil {
		return err
	}
	session.summaryPending = nil
	return nil
}

// startEvidence 将最多一个采集任务交给独立协程，网络循环持续处理十秒心跳。
func (session *session) startEvidence(ctx context.Context, envelope protocol.Envelope) error {
	if session.client.Evidence == nil {
		return errors.New("EVIDENCE_UNAVAILABLE")
	}
	if session.evidenceBusy {
		return session.rejectBusyEvidence(ctx, envelope)
	}
	session.evidenceBusy = true
	binding := evidence.Binding{HostID: session.client.HostID, AgentID: session.client.Identity.AgentID, RecoveryGeneration: session.client.Identity.RecoveryGeneration, Epoch: session.epoch}
	var deadlinePayload struct {
		Deadline string `json:"deadline"`
	}
	_ = json.Unmarshal(envelope.Payload, &deadlinePayload)
	deadline, _ := time.Parse(time.RFC3339Nano, deadlinePayload.Deadline)
	go func() {
		response := session.client.Evidence.Collect(ctx, envelope, binding)
		completed := evidenceResult{correlationID: envelope.MessageID, deadline: deadline, response: response}
		select {
		case session.evidenceResults <- completed:
		case <-ctx.Done():
		}
	}()
	return nil
}

// rejectBusyEvidence 返回固定拒绝且不启动第二个采集器，防止并发请求挤爆资源。
func (session *session) rejectBusyEvidence(ctx context.Context, envelope protocol.Envelope) error {
	var request evidence.Request
	if strictjson.Decode(envelope.Payload, &request) != nil {
		return errors.New("FRAME_REJECTED")
	}
	response := evidence.Response{EvidenceType: request.EvidenceType, HostID: session.client.HostID, Status: "REJECTED", Reason: "EVIDENCE_RATE_LIMITED", CollectedAt: time.Now().UTC().Format(time.RFC3339Nano), Source: "os-process", Quality: []string{"EVIDENCE_RATE_LIMITED"}, Content: map[string]any{}}
	if request.Parameters.SourceID != nil {
		response.Source = *request.Parameters.SourceID
	}
	_, err := session.send(ctx, "EVIDENCE_RESPONSE", &envelope.MessageID, response)
	return err
}

// sendEvidence 在交付前再次检查 deadline 和编码预算，迟到结果不得交付。
func (session *session) sendEvidence(ctx context.Context, completed evidenceResult) error {
	if !completed.deadline.IsZero() && !time.Now().Before(completed.deadline) {
		return nil
	}
	if err := evidence.ValidateResponse(completed.response); err != nil {
		return err
	}
	_, err := session.send(ctx, "EVIDENCE_RESPONSE", &completed.correlationID, completed.response)
	return err
}
