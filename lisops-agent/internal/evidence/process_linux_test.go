package evidence

import (
	"strings"
	"testing"
	"time"
)

// TestLinuxProcessCounterFixture 固定 Linux stat 索引与含括号名称，验证计数可复算。
func TestLinuxProcessCounterFixture(t *testing.T) {
	fields := make([]string, 22)
	for index := range fields {
		fields[index] = "0"
	}
	fields[0] = "R"
	fields[1] = "42"
	fields[11] = "150"
	fields[12] = "50"
	fields[19] = "1000"
	fields[21] = "2"
	encoded := "123 (worker (fixture)) " + strings.Join(fields, " ")
	counter, err := parseLinuxProcess(encoded, 100, time.Unix(1700000000, 0))
	if err != nil {
		t.Fatal(err)
	}
	if counter.process.PID != 123 || counter.process.PPID != 42 || counter.cpuSeconds != 2 || counter.identity != "1000" || counter.process.Name != "worker (fixture)" {
		t.Fatal("Linux process fixture decoded wrong")
	}
	expected := time.Unix(1700000010, 0).UTC().Format(time.RFC3339Nano)
	if counter.process.StartedAt == nil || *counter.process.StartedAt != expected {
		t.Fatal("process start time mismatch")
	}
}
