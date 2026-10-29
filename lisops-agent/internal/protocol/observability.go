package protocol

import (
	"encoding/json"
	"errors"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

// PointAck 承载服务端明确逐点结果，不等同于传输层心跳确认。
type PointAck struct {
	SampleID string `json:"sampleId"`
	Status   string `json:"status"`
	Reason   string `json:"reason"`
}

// MetricAck 对批次中的每点分别确认，缺失回执点继续由持久队列保留。
type MetricAck struct {
	Points []PointAck `json:"points"`
}

// SummaryAck 只确认持久丢弃摘要接收，不能移除指标值。
type SummaryAck struct {
	SpoolGeneration string `json:"spoolGeneration"`
	LossSeq         uint64 `json:"lossSeq"`
}

// validateMetricBatch 在信封层检查固定批次属性，逐点目录与登记由接收服务复核。
func validateMetricBatch(message *DecodedMessage) error {
	envelope := message.Envelope
	var batch struct {
		Samples []json.RawMessage `json:"samples"`
	}
	if envelope.CorrelationID != nil || strictjson.Decode(envelope.Payload, &batch) != nil || len(batch.Samples) < 1 || len(batch.Samples) > 200 {
		return errors.New("INVALID_METRICS_BATCH")
	}
	return nil
}

// validateMetricAck 要求当前批次关联并限制逐点回执规模。
func validateMetricAck(message *DecodedMessage) error {
	envelope := message.Envelope
	var ack MetricAck
	if envelope.CorrelationID == nil || strictjson.Decode(envelope.Payload, &ack) != nil || len(ack.Points) < 1 || len(ack.Points) > 200 {
		return errors.New("INVALID_METRICS_ACK")
	}
	for _, point := range ack.Points {
		if !ValidID(point.SampleID) || (point.Status != "STORED" && point.Status != "RETRY" && point.Status != "REJECTED" && point.Status != "UNAVAILABLE") {
			return errors.New("INVALID_METRICS_ACK")
		}
	}
	message.MetricAck = &ack
	return nil
}

// validateDiscard 只检查主动摘要消息方向，完整精确身份字段在业务层严格解码。
func validateDiscard(message *DecodedMessage) error {
	envelope := message.Envelope
	if envelope.CorrelationID != nil || strictjson.Validate(envelope.Payload) != nil {
		return errors.New("INVALID_DISCARD")
	}
	return nil
}

// validateDiscardAck 拒绝无关联或越界序号，摘要不能冒充逐点成功确认。
func validateDiscardAck(message *DecodedMessage) error {
	envelope := message.Envelope
	var ack SummaryAck
	if envelope.CorrelationID == nil || strictjson.Decode(envelope.Payload, &ack) != nil || !ValidID(ack.SpoolGeneration) || !safePositive(ack.LossSeq) {
		return errors.New("INVALID_DISCARD_ACK")
	}
	message.SummaryAck = &ack
	return nil
}

// validateEvidenceRequest 固定请求方向和 JSON 结构，探针调度器再次校验可信授权与参数。
func validateEvidenceRequest(message *DecodedMessage) error {
	envelope := message.Envelope
	if envelope.CorrelationID != nil || strictjson.Validate(envelope.Payload) != nil {
		return errors.New("INVALID_EVIDENCE_REQUEST")
	}
	return nil
}

// validateEvidenceResponse 固定证据关联与对象响应，完整预算由发送边界再次检查。
func validateEvidenceResponse(message *DecodedMessage) error {
	envelope := message.Envelope
	if envelope.CorrelationID == nil || strictjson.Validate(envelope.Payload) != nil {
		return errors.New("INVALID_EVIDENCE_RESPONSE")
	}
	return nil
}
