package metrics

import (
	"context"
	"github.com/shirou/gopsutil/v4/cpu"
	"testing"
)

// TestLinuxCPUFixture 验证成熟库的原始时间映射仍排除 guest，并把 iowait 计入空闲。
func TestLinuxCPUFixture(t *testing.T) {
	previous, err := linuxCPUCounterPair(cpu.TimesStat{User: 1, System: 1, Idle: 7, Iowait: 1, Guest: .5})
	if err != nil || previous != [2]uint64{100000000, 80000000} {
		t.Fatal("CPU first fixture invalid", err)
	}
	current, err := linuxCPUCounterPair(cpu.TimesStat{User: 1.2, System: 1.3, Idle: 7.5, Iowait: 1, Guest: .99})
	if err != nil {
		t.Fatal(err)
	}
	percent := DeltaPercent(previous, current)
	if percent == nil || *percent != 50 {
		t.Fatal("CPU hand-computed 50% mismatch")
	}
}

// TestLinuxLoadPartialFailure 验证截断与非有限 load 只标对应缺值，正常值和独立 uptime 仍可保留。
func TestLinuxLoadPartialFailure(t *testing.T) {
	observations := parseLinuxLoads("1.5 NaN 3.0")
	if len(observations) != 3 || *observations[0].Value != 1.5 || observations[1].Value != nil || *observations[2].Value != 3 {
		t.Fatal("load partial failure erased valid values")
	}
	for _, encoded := range []string{"", "Inf", "-1", "bad"} {
		if linuxUptime(encoded).Value != nil {
			t.Fatal("invalid uptime became numeric")
		}
	}
	if len(parseLinuxLoads("1")) != 3 || linuxUptime("123.5 0").Value == nil {
		t.Fatal("truncated load or valid uptime failed")
	}
}

// TestRealLinuxBasicCollection 短时读取真实 Linux CPU/内存，首样本不编造利用率。
func TestRealLinuxBasicCollection(t *testing.T) {
	baseline := cpuBaseline{}
	observations, err := linuxCPU(context.Background(), &baseline)
	if err != nil {
		t.Fatal(err)
	}
	if observations[0].Value != nil || observations[0].Quality != "INSUFFICIENT_SAMPLE" {
		t.Fatal("first real CPU sample became numeric")
	}
	memory, err := linuxMemory(context.Background())
	if err != nil || len(memory) != 5 || memory[0].Value == nil || *memory[0].Value <= 0 {
		t.Fatal("real Linux memory unavailable", err)
	}
}
