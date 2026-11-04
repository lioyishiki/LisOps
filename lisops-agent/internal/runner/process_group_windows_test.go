package runner

import (
	"context"
	"testing"
)

// TestWindowsExplicitlyRejectsExecution 保证 Windows 不会因采集兼容而执行远端命令。
func TestWindowsExplicitlyRejectsExecution(t *testing.T) {
	command, _ := Build("uname", 1, []string{})
	started := false
	outcome := Run(context.Background(), command, func(Started) error { started = true; return nil })
	if started || outcome.Reason != "EXECUTION_PLATFORM_UNSUPPORTED" || outcome.Status != "FAILED" {
		t.Fatal(outcome)
	}
}
