// Package hostsource 固定系统统计的本机来源，环境变量不能把探针转向其他 proc/sys 树。
package hostsource

import (
	"context"

	"github.com/shirou/gopsutil/v4/common"
)

// Context 保留取消与期限，并覆盖 gopsutil 的路径环境默认值。
func Context(ctx context.Context) context.Context {
	return context.WithValue(ctx, common.EnvKey, common.EnvMap{
		common.HostProcEnvKey: "/proc", common.HostSysEnvKey: "/sys",
		common.HostEtcEnvKey: "/etc", common.HostVarEnvKey: "/var",
		common.HostRunEnvKey: "/run", common.HostDevEnvKey: "/dev",
		common.HostRootEnvKey: "/", common.HostProcMountinfo: "/proc/self/mountinfo",
	})
}
