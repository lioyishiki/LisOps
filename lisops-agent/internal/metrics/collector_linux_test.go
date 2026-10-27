package metrics

import (
	"context"
	"testing"
)

// TestLinuxCPUFixture 排除 guest 重复计数并按手算验证利用率。
func TestLinuxCPUFixture(t *testing.T) {
	previous, cores, err := parseLinuxCPU("cpu 100 0 100 800 0 0 0 0 50 0\ncpu0 0\ncpu1 0\n")
	if err != nil || cores != 2 || previous != [2]uint64{1000, 800} {
		t.Fatal("CPU first fixture invalid", err)
	}
	current, _, err := parseLinuxCPU("cpu 120 0 130 850 0 0 0 0 99 0\ncpu0 0\ncpu1 0\n")
	if err != nil {
		t.Fatal(err)
	}
	percent := DeltaPercent(previous, current)
	if percent == nil || *percent != 50 {
		t.Fatal("CPU hand-computed 50% mismatch")
	}
	if _, _, err := parseLinuxCPU("cpu unavailable 0 1 1\n"); err == nil {
		t.Fatal("malformed Linux counters accepted")
	}
}

// TestLinuxNetworkFixture 固定验证内核列索引，避免把包数当作字节或错误数。
func TestLinuxNetworkFixture(t *testing.T) {
	counters, err := parseLinuxNetwork("eth0: 1000 2 3 4 5 6 7 8 2000 10 11 12 13 14 15 16\n")
	if err != nil {
		t.Fatal(err)
	}
	counter := counters["eth0"]
	if counter.receive != 1000 || counter.transmit != 2000 || counter.receiveErrors != 3 || counter.transmitErrors != 11 {
		t.Fatal("Linux network columns incorrect")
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
