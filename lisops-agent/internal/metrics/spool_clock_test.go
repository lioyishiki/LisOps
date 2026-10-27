package metrics

import (
	"encoding/json"
	"testing"
	"time"
)

// TestSpoolClockRollbackAndBootChange 验证进程重启后的回拨不减龄，操作系统换 boot 则精确淘汰旧点。
func TestSpoolClockRollbackAndBootChange(t *testing.T) {
	directory := t.TempDir()
	spool, err := OpenSpool(directory)
	if err != nil {
		t.Fatal(err)
	}
	clock := ageStamp{BootID: "boot-a", UptimeMs: 1000000}
	spool.clock = func() (ageStamp, error) { return clock, nil }
	now := time.Now()
	point := testPoint(t, now.UnixMilli())
	if err := spool.Enqueue([]Point{point}, now); err != nil {
		t.Fatal(err)
	}
	reopened, err := OpenSpool(directory)
	if err != nil {
		t.Fatal(err)
	}
	reopened.clock = func() (ageStamp, error) { return clock, nil }
	clock.UptimeMs += 300000
	pending, err := reopened.Pending(now.Add(-time.Hour))
	if err != nil || len(pending) != 1 || pending[0].SampleAgeMs != 300000 {
		t.Fatal("wall rollback extended age", pending, err)
	}
	clock.BootID = "boot-b"
	clock.UptimeMs = 1000
	pending, err = reopened.Pending(now.Add(-2 * time.Hour))
	if err != nil || len(pending) != 0 {
		t.Fatal("unprovable boot age retained payload", err)
	}
	summaries, err := reopened.Summaries(now.Add(-2 * time.Hour))
	if err != nil || len(summaries) != 1 || summaries[0].Points[0].SampleID != point.SampleID {
		t.Fatal("boot loss not precise", summaries, err)
	}
	clock.BootID = "boot-c"
	summaries, err = reopened.Summaries(now)
	if err != nil || len(summaries) != 1 || summaries[0].Reason != "SUMMARY_INCOMPLETE" || summaries[0].MissingSummaryCount != 1 {
		t.Fatal("old summary loss not visible", summaries, err)
	}
}

// TestSpoolFiveMinuteAllocationBudget 测量二十二系列二十轮的真实逻辑与分配字节，不把 JSON 大小冒充磁盘占用。
func TestSpoolFiveMinuteAllocationBudget(t *testing.T) {
	spool, err := OpenSpool(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	clock := ageStamp{BootID: "budget-clock", UptimeMs: 1000000}
	spool.clock = func() (ageStamp, error) { return clock, nil }
	now := time.Now()
	points := make([]Point, 0, 440)
	for round := 0; round < 20; round++ {
		for _, definition := range Catalog() {
			observation := Observation{Metric: definition.Name, Value: numberPointer(1)}
			if definition.Dimension != "" {
				observation.Dimension = definition.Dimension
				observation.Alias = "registered"
			}
			point, err := Bind(observation, map[string]string{"host_id": testHostID, "agent_id": testAgentID}, now.UnixMilli()+int64(round)*15000)
			if err != nil {
				t.Fatal(err)
			}
			points = append(points, point)
		}
	}
	if err := spool.Enqueue(points, now); err != nil {
		t.Fatal(err)
	}
	budget, err := spool.Budget()
	if err != nil || len(spool.points) != 440 || len(spool.losses) != 0 || budget.AllocatedBytes > spoolLimit || budget.ChargedPointBytes > pointLimit {
		t.Fatal("five minute budget exceeded", budget, err)
	}
	encoded, _ := json.Marshal(budget)
	t.Log("SPOOL_BUDGET_JSON=" + string(encoded))
	clock.UptimeMs += 600000
	if _, err := spool.Pending(now.Add(10 * time.Minute)); err != nil {
		t.Fatal(err)
	}
	summaryBudget, err := spool.Budget()
	if err != nil || len(spool.points) != 0 || len(spool.losses) == 0 || spool.state.MissingSummaries == 0 || summaryBudget.ChargedSummaryBytes > summaryLimit || summaryBudget.AllocatedBytes > spoolLimit {
		t.Fatal("summary accounting exceeded", summaryBudget, err)
	}
	encoded, _ = json.Marshal(summaryBudget)
	t.Log("SUMMARY_BUDGET_JSON=" + string(encoded))
}
