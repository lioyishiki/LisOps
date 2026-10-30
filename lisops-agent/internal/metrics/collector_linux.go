package metrics

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/hostsource"
	"github.com/shirou/gopsutil/v4/cpu"
	"github.com/shirou/gopsutil/v4/disk"
	"github.com/shirou/gopsutil/v4/mem"
	"golang.org/x/sys/unix"
)

// platformSources 仅注册有限 Linux 系统接口，挂载与网络由显式配置决定。
func platformSources(configuration config.Metrics) map[string]func(context.Context) ([]Observation, error) {
	var previousCPU cpuBaseline
	previousNetwork := make(map[string]networkCounter)
	return map[string]func(context.Context) ([]Observation, error){
		"cpu":    func(ctx context.Context) ([]Observation, error) { return linuxCPU(ctx, &previousCPU) },
		"memory": linuxMemory,
		"disk":   func(ctx context.Context) ([]Observation, error) { return linuxDisks(ctx, configuration.Mounts) },
		"network": func(ctx context.Context) ([]Observation, error) {
			return linuxNetworks(ctx, configuration.Networks, previousNetwork)
		},
	}
}

// linuxCPU 使用库提供的累计时间，guest 已包含在 user/nice 中，iowait 仍计入空闲。
func linuxCPU(ctx context.Context, previous *cpuBaseline) ([]Observation, error) {
	stat, cores, err := systemCPU(ctx)
	if err != nil {
		return nil, err
	}
	current, err := linuxCPUCounterPair(stat)
	if err != nil {
		return nil, err
	}
	observations := []Observation{cpuObservation(previous.counters, current, previous.cores != cores), Gauge("cpu_logical_cores", float64(cores))}
	*previous = cpuBaseline{counters: current, cores: cores}
	// 库的 load API 在单字段失败时整组回退，uptime API 只返回整数秒；保留逐项质量与小数精度。
	load, _ := os.ReadFile("/proc/loadavg")
	observations = append(observations, parseLinuxLoads(string(load))...)
	up, _ := os.ReadFile("/proc/uptime")
	return append(observations, linuxUptime(string(up))), ctx.Err()
}

// linuxCPUCounterPair 排除 guest 重复计账，并把 iowait 纳入原有空闲口径。
func linuxCPUCounterPair(stat cpu.TimesStat) ([2]uint64, error) {
	return cpuCounterPair(stat.User+stat.Nice+stat.System+stat.Idle+stat.Iowait+stat.Irq+stat.Softirq+stat.Steal, stat.Idle+stat.Iowait)
}

// parseLinuxLoads 对三个 load 逐项检查有限数值，坏字段只使该指标缺值而不抹掉 CPU。
func parseLinuxLoads(encoded string) []Observation {
	fields := strings.Fields(encoded)
	observations := make([]Observation, 0, 3)
	for index, semantic := range []string{"cpu_load1", "cpu_load5", "cpu_load15"} {
		observation := Missing(semantic, "UNAVAILABLE")
		if index < len(fields) {
			number, err := strconv.ParseFloat(fields[index], 64)
			if err == nil && number >= 0 && !math.IsNaN(number) && !math.IsInf(number, 0) {
				observation = Gauge(semantic, number)
			}
		}
		observations = append(observations, observation)
	}
	return observations
}

// linuxUptime 对独立 uptime 来源保留明确缺值，不让坏值终止整轮指标采集。
func linuxUptime(encoded string) Observation {
	fields := strings.Fields(encoded)
	if len(fields) > 0 {
		number, err := strconv.ParseFloat(fields[0], 64)
		if err == nil && number >= 0 && !math.IsNaN(number) && !math.IsInf(number, 0) {
			return Gauge("uptime_seconds", number)
		}
	}
	return Missing("uptime_seconds", "UNAVAILABLE")
}

// linuxMemory 要求内核原生 MemAvailable，禁止库在缺失时用估算值替代。
func linuxMemory(ctx context.Context) ([]Observation, error) {
	encoded, err := os.ReadFile("/proc/meminfo")
	if err != nil {
		return nil, err
	}
	if !bytes.HasPrefix(encoded, []byte("MemAvailable:")) && !bytes.Contains(encoded, []byte("\nMemAvailable:")) {
		return nil, errors.New("MEMORY_AVAILABLE_UNAVAILABLE")
	}
	memory, err := mem.VirtualMemoryWithContext(hostsource.Context(ctx))
	if err != nil {
		return nil, err
	}
	observations, err := physicalMemory(memory)
	if err != nil || memory.SwapFree > memory.SwapTotal {
		return nil, errors.New("MEMORY_COUNTER_INVALID")
	}
	return append(observations, Gauge("memory_swap_used_bytes", float64(memory.SwapTotal-memory.SwapFree))), ctx.Err()
}

// linuxDisks 在身份检查后通过成熟库读取容量，百分比继续使用项目规定的总容量分母。
func linuxDisks(ctx context.Context, mounts []config.Mount) ([]Observation, error) {
	observations := []Observation{}
	for _, mount := range mounts {
		if err := verifyLinuxMount(mount); err != nil {
			return nil, err
		}
		usage, err := disk.UsageWithContext(hostsource.Context(ctx), mount.Path)
		if err != nil {
			return nil, err
		}
		capacity, err := diskCapacity(usage, mount)
		if err != nil {
			return nil, err
		}
		inode := Missing("disk_inode_utilization_percent", "UNAVAILABLE")
		if usage.InodesTotal > 0 && usage.InodesFree <= usage.InodesTotal {
			inode = Gauge("disk_inode_utilization_percent", 100*float64(usage.InodesTotal-usage.InodesFree)/float64(usage.InodesTotal))
		}
		inode.Dimension, inode.Alias = "mount", mount.Alias
		observations = append(observations, append(capacity, inode)...)
	}
	return observations, ctx.Err()
}

// verifyLinuxMount 保留注册身份、无符号链接和伪文件系统门禁，容量库不能替代这些授权约束。
func verifyLinuxMount(mount config.Mount) error {
	if !registeredLinuxMount(mount) {
		return errors.New("MAPPING_CHANGED")
	}
	canonical, err := filepath.EvalSymlinks(mount.Path)
	if err != nil || canonical != filepath.Clean(mount.Path) {
		return errors.New("MAPPING_CHANGED")
	}
	var identity unix.Stat_t
	if err := unix.Stat(mount.Path, &identity); err != nil {
		return err
	}
	device := fmt.Sprintf("%d:%d", unix.Major(uint64(identity.Dev)), unix.Minor(uint64(identity.Dev)))
	if device != mount.DeviceIdentity {
		return errors.New("MAPPING_CHANGED")
	}
	var filesystem unix.Statfs_t
	if err := unix.Statfs(mount.Path, &filesystem); err != nil {
		return err
	}
	switch filesystem.Type {
	case unix.PROC_SUPER_MAGIC, unix.SYSFS_MAGIC, unix.CGROUP_SUPER_MAGIC, unix.CGROUP2_SUPER_MAGIC, unix.DEVPTS_SUPER_MAGIC, unix.DEBUGFS_MAGIC, unix.TRACEFS_MAGIC, unix.SECURITYFS_MAGIC:
		return errors.New("DISK_FILESYSTEM_REJECTED")
	}
	return nil
}

// registeredLinuxMount 只核对登记路径的 mountinfo 身份，普通子目录不能冒充独立挂载。
func registeredLinuxMount(mount config.Mount) bool {
	encoded, err := os.ReadFile("/proc/self/mountinfo")
	if err != nil || len(encoded) > 4*1024*1024 {
		return false
	}
	decoder := strings.NewReplacer(`\040`, " ", `\011`, "\t", `\012`, "\n", `\134`, `\`)
	for _, line := range strings.Split(string(encoded), "\n") {
		fields := strings.Fields(line)
		if len(fields) > 5 && decoder.Replace(fields[4]) == filepath.Clean(mount.Path) && fields[2] == mount.DeviceIdentity {
			return true
		}
	}
	return false
}

// linuxNetworks 复用库的原始累计量适配，保持登记集合与单调差分。
func linuxNetworks(ctx context.Context, networks []config.Network, previous map[string]networkCounter) ([]Observation, error) {
	observations, err := systemNetworks(ctx, networks, previous)
	if err != nil {
		return nil, err
	}
	return observations, ctx.Err()
}
