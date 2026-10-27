package metrics

import (
	"context"
	"io"
	"log/slog"
	"testing"
	"time"
)

// countingSampler 为虚拟十五秒时钟返回一条受控有效观测。
type countingSampler struct{}

// Collect 生成无外部来源的调度 fixture，生产入口不使用该实现。
func (*countingSampler) Collect(context.Context) Collection {
	return Collection{Observations: []Observation{Gauge("cpu_logical_cores", 4)}, Unavailable: map[string]string{}}
}

// TestTenMinuteScheduleAndCancellation 验证十分钟四十个计划tick、默认观测时间及取消后不采集。
func TestTenMinuteScheduleAndCancellation(t *testing.T) {
	spool, err := OpenSpool(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	collector := Runtime{Collector: &countingSampler{}, Spool: spool, HostID: testHostID, AgentID: testAgentID, Logger: slog.New(slog.NewTextHandler(io.Discard, nil))}
	collector.initialize()
	sampling := make(chan time.Time, 40)
	anchor := time.Now().Add(-10 * time.Minute)
	for round := 1; round <= 40; round++ {
		sampling <- anchor.Add(time.Duration(round) * 15 * time.Second)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	completed := make(chan error, 1)
	go func() { completed <- collector.loop(ctx, sampling, make(chan time.Time)) }()
	deadline := time.Now().Add(5 * time.Second)
	count := 0
	for time.Now().Before(deadline) {
		spool.lock.Lock()
		count = len(spool.points)
		spool.lock.Unlock()
		if count == 40 {
			break
		}
		time.Sleep(time.Millisecond)
	}
	if count != 40 {
		t.Fatalf("expected 40 planned samples, got %d", count)
	}
	cancel()
	if err := <-completed; err != nil {
		t.Fatal(err)
	}
	sampling <- time.Now().Add(15 * time.Second)
	spool.lock.Lock()
	defer spool.lock.Unlock()
	if len(spool.points) != 40 {
		t.Fatal("sample produced after cancellation")
	}
}

// TestMissedSchedulePeriods 验证慢轮导致两个计划 tick 遗漏时有明确累计计数。
func TestMissedSchedulePeriods(t *testing.T) {
	runtime := Runtime{Logger: slog.New(slog.NewTextHandler(io.Discard, nil))}
	anchor := time.Now()
	for _, offset := range []time.Duration{0, 15 * time.Second, 60 * time.Second} {
		runtime.recordSchedule(anchor.Add(offset))
	}
	if runtime.skippedPeriods != 2 {
		t.Fatal("skipped periods were not recorded", runtime.skippedPeriods)
	}
}
