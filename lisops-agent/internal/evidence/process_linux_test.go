package evidence

import (
	"strings"
	"testing"
	"time"
)

// TestLinuxProcessSafeIdentityFixture 固定含括号短名称与未舍入启动身份，统计字段不再自解析。
func TestLinuxProcessSafeIdentityFixture(t *testing.T) {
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
	counter, err := parseLinuxProcessIdentity(encoded, processClock{ticks: 100, boot: time.Unix(1700000000, 0)})
	if err != nil {
		t.Fatal(err)
	}
	if counter.process.PID != 123 || counter.identity != "1000" || counter.process.Name != "worker (fixture)" || counter.process.Status != "R" {
		t.Fatal("Linux safe metadata decoded wrong")
	}
	if counter.readable || counter.cpuSeconds != 0 || counter.process.RSSBytes != nil {
		t.Fatal("safe identity adapter must not calculate CPU/RSS")
	}
	if counter.process.StartedAt == nil || *counter.process.StartedAt != time.Unix(1700000010, 0).UTC().Format(time.RFC3339Nano) {
		t.Fatal("native start precision changed")
	}
}
