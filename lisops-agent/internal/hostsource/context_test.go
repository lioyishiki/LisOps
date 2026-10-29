package hostsource

import (
	"context"
	"testing"

	"github.com/shirou/gopsutil/v4/common"
)

// TestNativeRootsAndCancellation 验证库环境覆盖不会改变本机根，且调用期限仍向下传播。
func TestNativeRootsAndCancellation(t *testing.T) {
	t.Setenv("HOST_PROC", "/unapproved/proc")
	original, cancel := context.WithCancel(context.Background())
	ctx := Context(original)
	roots := ctx.Value(common.EnvKey).(common.EnvMap)
	if roots[common.HostProcEnvKey] != "/proc" || roots[common.HostSysEnvKey] != "/sys" || roots[common.HostProcMountinfo] != "/proc/self/mountinfo" {
		t.Fatal("native system roots changed")
	}
	cancel()
	if ctx.Err() != context.Canceled {
		t.Fatal("source context lost cancellation")
	}
}
