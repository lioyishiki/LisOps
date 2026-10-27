package metrics

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"math"
	"strings"
	"testing"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
)

const testHostID = "00000000-0000-4000-8000-0000000000ab"
const testAgentID = "00000000-0000-4000-8000-0000000000cd"

// TestCanonicalPointAndUnavailable 验证冻结键序、稳定 UUID 和缺值不伪造零。
func TestCanonicalPointAndUnavailable(t *testing.T) {
	point := testPoint(t, 1700000000000)
	expected := `{"__name__":"lisops_host_cpu_utilization_percent_v1","agent_id":"00000000-0000-4000-8000-0000000000cd","host_id":"00000000-0000-4000-8000-0000000000ab"}` + "\n1700000000000"
	if point.Key() != expected || len(point.SampleID) != 36 {
		t.Fatalf("wrong canonical identity: %s", point.Key())
	}
	repeated := testPoint(t, 1700000000000)
	if point.SampleID != repeated.SampleID {
		t.Fatal("sample identity changed")
	}
	missing, err := Bind(Missing("cpu_utilization_percent", "INSUFFICIENT_SAMPLE"), map[string]string{"host_id": testHostID, "agent_id": testAgentID}, 1700000000001)
	if err != nil || missing.Value != nil || missing.Availability != "UNAVAILABLE" {
		t.Fatal("missing sample became zero", err)
	}
	for _, number := range []float64{math.NaN(), math.Inf(1), -1, 100.1} {
		if _, err := Bind(Gauge("cpu_utilization_percent", number), map[string]string{"host_id": testHostID, "agent_id": testAgentID}, 1700000000000); err == nil {
			t.Fatal("invalid CPU accepted")
		}
	}
	if len(Catalog()) != 22 {
		t.Fatal("catalog contract changed")
	}
}

// TestCanonicalUUIDBoundaries 验证大小写和非 UUID 输入均不能改变持久指标点的规范身份。
func TestCanonicalUUIDBoundaries(t *testing.T) {
	spool, err := OpenSpool(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	// 分别覆盖空值、普通协议 ID、无连字符及大写 UUID；合法小写仍须保留原字节。
	for _, invalid := range []string{"", "host-1", strings.ReplaceAll(testHostID, "-", ""), strings.ToUpper(testHostID)} {
		for _, labels := range []map[string]string{{"host_id": invalid, "agent_id": testAgentID}, {"host_id": testHostID, "agent_id": invalid}} {
			if _, err := Bind(Gauge("cpu_utilization_percent", 10), labels, 1700000000000); err == nil {
				t.Fatal("noncanonical point identity accepted")
			}
			if err := spool.Bind(labels["host_id"], labels["agent_id"]); err == nil {
				t.Fatal("noncanonical spool identity accepted")
			}
		}
	}
	if spool.state.HostID != "" || spool.state.AgentID != "" {
		t.Fatal("rejected identity mutated spool binding")
	}
	if err := spool.Bind(testHostID, testAgentID); err != nil {
		t.Fatal(err)
	}
	point := testPoint(t, time.Now().UnixMilli())
	if err := spool.Enqueue([]Point{point}, time.Now()); err != nil {
		t.Fatal(err)
	}
	invalidPoint := point
	invalidPoint.HostID = strings.ToUpper(testHostID)
	if err := spool.Enqueue([]Point{invalidPoint}, time.Now()); err == nil {
		t.Fatal("spool accepted noncanonical point identity")
	}
	reopened, err := OpenSpool(spool.directory)
	if err != nil || reopened.points[point.SampleID].Point.Key() != point.Key() {
		t.Fatal("canonical persisted point identity changed", err)
	}
}

// TestCPUDeltasAndNetworkReset 验证首样本、回退、有效零增量及网络回退的缺值语义。
func TestCPUDeltasAndNetworkReset(t *testing.T) {
	for _, sample := range []struct {
		previous, current [2]uint64
		expected          *float64
	}{{[2]uint64{}, [2]uint64{100, 60}, nil}, {[2]uint64{100, 60}, [2]uint64{90, 65}, nil}, {[2]uint64{100, 60}, [2]uint64{200, 110}, numberPointer(50)}, {[2]uint64{100, 60}, [2]uint64{200, 160}, numberPointer(0)}} {
		actual := DeltaPercent(sample.previous, sample.current)
		if !sameNumber(actual, sample.expected) {
			t.Fatal("CPU delta mismatch")
		}
	}
	now := time.Now()
	observations := networkObservations("aggregate", networkCounter{receive: 100, transmit: 200, at: now}, networkCounter{receive: 50, transmit: 300, at: now.Add(time.Second)})
	if observations[4].Value != nil || observations[5].Value != nil {
		t.Fatal("reset rate became numeric")
	}
}

// TestSpoolRestartAcksAndRetention 验证重启稳定身份、部分回执、十分钟与摘要二十四小时恰界。
func TestSpoolRestartAcksAndRetention(t *testing.T) {
	directory := t.TempDir()
	spool, err := OpenSpool(directory)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	clock := ageStamp{BootID: "controlled-boot", UptimeMs: 1000000}
	spool.clock = func() (ageStamp, error) { return clock, nil }
	points := []Point{testPoint(t, now.UnixMilli()), testPoint(t, now.UnixMilli()+1)}
	if err := spool.Enqueue(points, now); err != nil {
		t.Fatal(err)
	}
	reopened, err := OpenSpool(directory)
	if err != nil {
		t.Fatal(err)
	}
	reopened.clock = func() (ageStamp, error) { return clock, nil }
	clock.UptimeMs += int64((5 * time.Minute) / time.Millisecond)
	pending, err := reopened.Pending(now.Add(5 * time.Minute))
	if err != nil || len(pending) != 2 || pending[0].SampleID != points[0].SampleID || *pending[0].Value != *points[0].Value {
		t.Fatal("restart changed retained points", err)
	}
	if err := reopened.Acknowledge(points[0].SampleID, "RETRY"); err != nil {
		t.Fatal(err)
	}
	if len(reopened.points) != 2 {
		t.Fatal("retry deleted payload")
	}
	if err := reopened.Acknowledge(points[0].SampleID, "STORED"); err != nil {
		t.Fatal(err)
	}
	clock.UptimeMs += int64((5 * time.Minute) / time.Millisecond)
	pending, err = reopened.Pending(now.Add(10 * time.Minute))
	if err != nil || len(pending) != 0 {
		t.Fatal("TTL boundary retained point", err)
	}
	summaries, err := reopened.Summaries(now.Add(10 * time.Minute))
	if err != nil || len(summaries) != 1 || summaries[0].Count != 1 || summaries[0].Points[0].SampleID != points[1].SampleID {
		t.Fatal("precise loss summary missing", err)
	}
	if err := reopened.AcknowledgeSummary("old-generation", summaries[0].LossSeq); err == nil {
		t.Fatal("foreign generation accepted")
	}
	clock.UptimeMs += int64((24 * time.Hour) / time.Millisecond)
	summaries, err = reopened.Summaries(now.Add(24*time.Hour + 10*time.Minute))
	if err != nil || len(summaries) != 1 || summaries[0].Reason != "SUMMARY_INCOMPLETE" || !summaries[0].SummaryIncomplete || summaries[0].Count != 0 {
		t.Fatal("missing summary not reported", err)
	}
	if err := reopened.AcknowledgeSummary(summaries[0].SpoolGeneration, summaries[0].LossSeq); err != nil {
		t.Fatal(err)
	}
	summaries, err = reopened.Summaries(now.Add(24*time.Hour + 10*time.Minute))
	if err != nil || len(summaries) != 0 {
		t.Fatal("acknowledged incomplete marker repeated", err)
	}
}

// TestSpoolCapacityAndConflict 验证有界字节账、最旧淘汰以及同点异值拒绝。
func TestSpoolCapacityAndConflict(t *testing.T) {
	spool, err := OpenSpool(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	old := testPoint(t, now.UnixMilli())
	if err := spool.Enqueue([]Point{old}, now); err != nil {
		t.Fatal(err)
	}
	conflict := old
	conflict.Value = numberPointer(20)
	if err := spool.Enqueue([]Point{conflict}, now); err == nil {
		t.Fatal("same point different value silently accepted")
	}
	// 用受控字节账触发生产淘汰分支，无需为基本自检写满二十 MiB。
	spool.pointBytes = pointLimit
	newPoint := testPoint(t, now.UnixMilli()+1)
	if err := spool.Enqueue([]Point{newPoint}, now); err != nil {
		t.Fatal(err)
	}
	if _, exists := spool.points[old.SampleID]; exists || len(spool.losses) != 1 {
		t.Fatal("capacity did not evict oldest")
	}
	if err := spool.Bind(testHostID, testAgentID); err != nil {
		t.Fatal(err)
	}
	if err := spool.Bind("00000000-0000-4000-8000-000000000002", "00000000-0000-4000-8000-000000000003"); err == nil {
		t.Fatal("buffer rebound to another identity")
	}
}

// TestCollectorIsolationAndSingleFlight 验证一个阻塞来源超时后其他来源继续且不重复启动。
func TestCollectorIsolationAndSingleFlight(t *testing.T) {
	blocked := make(chan struct{})
	defer close(blocked)
	collector := &Collector{sources: []*source{{name: "blocked", busy: make(chan struct{}, 1), collect: func(context.Context) ([]Observation, error) { <-blocked; return nil, nil }}, {name: "healthy", busy: make(chan struct{}, 1), collect: func(context.Context) ([]Observation, error) {
		return []Observation{Gauge("memory_total_bytes", 1)}, nil
	}}, {name: "panic", busy: make(chan struct{}, 1), collect: func(context.Context) ([]Observation, error) { panic("fixture") }}}}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Millisecond)
	defer cancel()
	first := collector.Collect(ctx)
	if len(first.Observations) != 1 || first.Unavailable["panic"] != "COLLECTOR_PANIC" || first.Unavailable["blocked"] != "COLLECTOR_TIMEOUT" {
		t.Fatal("collector isolation failed", first.Unavailable)
	}
	second := collector.Collect(context.Background())
	if second.Unavailable["blocked"] != "COLLECTOR_BUSY" || len(second.Observations) != 1 {
		t.Fatal("blocked collector accumulated work")
	}
}

// TestUnavailableRegistryAndDiskFreeView 验证只为显式登记系列生成缺值，并且网络视图不做磁盘 IO。
func TestUnavailableRegistryAndDiskFreeView(t *testing.T) {
	configuration := config.Metrics{Mounts: []config.Mount{{Alias: "root"}}, Networks: []config.Network{{Alias: "aggregate"}}}
	if len(unavailableObservations("disk", configuration)) != 5 || len(unavailableObservations("network", configuration)) != 6 {
		t.Fatal("registry expanded unexpectedly")
	}
	runtime := Runtime{Logger: slog.New(slog.NewTextHandler(io.Discard, nil))}
	if runtime.Outbound() != nil {
		t.Fatal("unprepared view visible")
	}
	runtime.view.Store(&Outbound{PreparedAt: time.Now().Add(-2 * time.Second)})
	if runtime.Outbound() != nil {
		t.Fatal("stale prepared points sent")
	}
	encoded, _ := json.Marshal(testPoint(t, 1700000000000))
	if strings.Contains(string(encoded), "host_id") || strings.Contains(string(encoded), "unit") {
		t.Fatal("local identity leaked into wire DTO")
	}
}

// testPoint 构造绑定明确且有限的观测，fixture 不进入生产采集路径。
func testPoint(t *testing.T, at int64) Point {
	t.Helper()
	point, err := Bind(Gauge("cpu_utilization_percent", 10), map[string]string{"host_id": testHostID, "agent_id": testAgentID}, at)
	if err != nil {
		t.Fatal(err)
	}
	return point
}

// numberPointer 为边界测试表达可空数值。
func numberPointer(number float64) *float64 { return &number }
