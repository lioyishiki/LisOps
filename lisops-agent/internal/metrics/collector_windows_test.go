package metrics

import (
	"context"
	"testing"

	"github.com/shirou/gopsutil/v4/cpu"
)

// TestWindowsLibraryCPUSemantics 验证中断时间不重复累加，首样本和 Windows 不支持项仍明确缺值。
func TestWindowsLibraryCPUSemantics(t *testing.T) {
	counters, err := windowsCPUCounterPair(cpu.TimesStat{User: 1, System: 1, Idle: 8, Irq: .8})
	if err != nil || counters != [2]uint64{100000000, 80000000} {
		t.Fatal("Windows IRQ counted twice", err)
	}
	observations, err := windowsCPU(context.Background(), &cpuBaseline{})
	if err != nil || observations[0].Quality != "INSUFFICIENT_SAMPLE" {
		t.Fatal("Windows first sample changed", err)
	}
	for _, observation := range observations[2:5] {
		if observation.Value != nil || observation.Quality != "UNSUPPORTED" {
			t.Fatal("Windows load became numeric")
		}
	}
}
