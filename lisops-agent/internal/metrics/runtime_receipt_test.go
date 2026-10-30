package metrics

import (
	"testing"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
)

// TestReceiptHidesStaleOutboundUntilDurableRefresh 验证回执排队后旧头批不可发送，部分确认持久后立即暴露下一批。
func TestReceiptHidesStaleOutboundUntilDurableRefresh(t *testing.T) {
	spool, err := OpenSpool(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	points := []Point{testPoint(t, now.UnixMilli()), testPoint(t, now.UnixMilli()+1), testPoint(t, now.UnixMilli()+2)}
	if err := spool.Enqueue(points, now); err != nil {
		t.Fatal(err)
	}
	runtime := Runtime{Spool: spool}
	if err := runtime.prepare(); err != nil {
		t.Fatal(err)
	}
	if len(runtime.Outbound().Points) != 3 {
		t.Fatal("initial pending view missing")
	}
	ack := protocol.MetricAck{Points: []protocol.PointAck{{SampleID: points[0].SampleID, Status: "STORED"}, {SampleID: points[1].SampleID, Status: "RETRY"}}}
	if err := runtime.QueueAck(ack); err != nil {
		t.Fatal(err)
	}
	if runtime.Outbound() != nil {
		t.Fatal("queued acknowledgement exposed stale head batch")
	}
	// 准备 tick 可以先于回执落盘执行；此时刷新旧磁盘内容仍不能重新开放发送。
	if err := runtime.prepare(); err != nil || runtime.Outbound() != nil {
		t.Fatal("preparation bypassed pending durable receipt", err)
	}
	if err := runtime.commitReceipt(<-runtime.acknowledgements); err != nil {
		t.Fatal(err)
	}
	snapshot := runtime.Outbound()
	if snapshot == nil || len(snapshot.Points) != 2 || snapshot.Points[0].SampleID != points[1].SampleID || snapshot.Points[1].SampleID != points[2].SampleID {
		t.Fatal("partial receipt did not immediately expose retained retry and omitted points")
	}
	reopened, err := OpenSpool(spool.directory)
	if err != nil || len(reopened.points) != 2 {
		t.Fatal("acknowledgement was not persisted before publishing", err)
	}
}

// TestReceiptQueueBoundAndFailureSuppression 验证队列满不会泄漏计数，非法回执不会使旧视图继续发送。
func TestReceiptQueueBoundAndFailureSuppression(t *testing.T) {
	spool, err := OpenSpool(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	point := testPoint(t, now.UnixMilli())
	if err := spool.Enqueue([]Point{point}, now); err != nil {
		t.Fatal(err)
	}
	runtime := Runtime{Spool: spool}
	for round := 0; round < 16; round++ {
		if err := runtime.QueueAck(protocol.MetricAck{Points: []protocol.PointAck{{SampleID: point.SampleID, Status: "RETRY"}}}); err != nil {
			t.Fatal(err)
		}
	}
	if err := runtime.QueueAck(protocol.MetricAck{}); err == nil || runtime.queuedReceipts.Load() != 16 {
		t.Fatal("full acknowledgement queue changed bounded receipt accounting")
	}
	for round := 0; round < 16; round++ {
		if err := runtime.commitReceipt(<-runtime.acknowledgements); err != nil {
			t.Fatal(err)
		}
	}
	if runtime.Outbound() == nil || runtime.queuedReceipts.Load() != 0 {
		t.Fatal("drained acknowledgement queue remained blocked")
	}
	if err := runtime.QueueAck(protocol.MetricAck{Points: []protocol.PointAck{{SampleID: point.SampleID, Status: "INVALID"}}}); err != nil {
		t.Fatal(err)
	}
	if err := runtime.commitReceipt(<-runtime.acknowledgements); err == nil || runtime.Outbound() != nil {
		t.Fatal("failed durable acknowledgement reopened stale outbound view")
	}
	reopened, err := OpenSpool(spool.directory)
	if err != nil || len(reopened.points) != 1 {
		t.Fatal("invalid acknowledgement removed retained payload", err)
	}
}

// TestSummaryReceiptRefreshesOutbound 验证摘要回执也先持久删除再发布新视图，且不遗留发送屏蔽。
func TestSummaryReceiptRefreshesOutbound(t *testing.T) {
	spool, err := OpenSpool(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	point := testPoint(t, now.UnixMilli())
	point.SampleAgeMs = pointRetention.Milliseconds()
	if err := spool.Enqueue([]Point{point}, now); err != nil {
		t.Fatal(err)
	}
	runtime := Runtime{Spool: spool}
	if err := runtime.prepare(); err != nil {
		t.Fatal(err)
	}
	summaries := runtime.Outbound().Summaries
	if len(summaries) != 1 {
		t.Fatal("expired point summary missing")
	}
	if err := runtime.QueueSummaryAck(protocol.SummaryAck{SpoolGeneration: summaries[0].SpoolGeneration, LossSeq: summaries[0].LossSeq}); err != nil {
		t.Fatal(err)
	}
	if runtime.Outbound() != nil {
		t.Fatal("summary receipt exposed stale summary")
	}
	if err := runtime.commitReceipt(<-runtime.acknowledgements); err != nil {
		t.Fatal(err)
	}
	if snapshot := runtime.Outbound(); snapshot == nil || len(snapshot.Summaries) != 0 || len(snapshot.Points) != 0 {
		t.Fatal("summary acknowledgement did not publish empty retained view")
	}
}
