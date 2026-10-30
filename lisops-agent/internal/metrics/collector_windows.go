package metrics

import (
	"context"
	"errors"
	"fmt"
	"net"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/hostsource"
	"github.com/shirou/gopsutil/v4/cpu"
	"github.com/shirou/gopsutil/v4/disk"
	"github.com/shirou/gopsutil/v4/mem"
	gpnet "github.com/shirou/gopsutil/v4/net"
	"golang.org/x/sys/windows"
)

// platformSources 使用库的只读系统接口；平台不支持项仍由项目明确标注。
func platformSources(configuration config.Metrics) map[string]func(context.Context) ([]Observation, error) {
	var previousCPU cpuBaseline
	previousNetwork := make(map[string]networkCounter)
	return map[string]func(context.Context) ([]Observation, error){
		"cpu":    func(ctx context.Context) ([]Observation, error) { return windowsCPU(ctx, &previousCPU) },
		"memory": windowsMemory,
		"disk":   func(ctx context.Context) ([]Observation, error) { return windowsDisks(ctx, configuration.Mounts) },
		"network": func(ctx context.Context) ([]Observation, error) {
			return windowsNetworks(ctx, configuration.Networks, previousNetwork)
		},
	}
}

// windowsCPU 只读取累计时间，Windows 的 irq 已包含在 system 中，不能重复计账。
func windowsCPU(ctx context.Context, previous *cpuBaseline) ([]Observation, error) {
	stat, cores, err := systemCPU(ctx)
	if err != nil {
		return nil, err
	}
	current, err := windowsCPUCounterPair(stat)
	if err != nil {
		return nil, err
	}
	observations := []Observation{cpuObservation(previous.counters, current, previous.cores != cores), Gauge("cpu_logical_cores", float64(cores)), Missing("cpu_load1", "UNSUPPORTED"), Missing("cpu_load5", "UNSUPPORTED"), Missing("cpu_load15", "UNSUPPORTED")}
	*previous = cpuBaseline{counters: current, cores: cores}
	// 库的 uptime 返回整数秒，复用 TTL 时钟的原生调用以保留原有毫秒精度。
	ticks, _, _ := getTickCount64.Call()
	return append(observations, Gauge("uptime_seconds", float64(ticks)/1000)), ctx.Err()
}

// windowsCPUCounterPair 不再次累加已包含在 system 内的中断时间。
func windowsCPUCounterPair(stat cpu.TimesStat) ([2]uint64, error) {
	return cpuCounterPair(stat.User+stat.System+stat.Idle, stat.Idle)
}

// windowsMemory 从物理可用内存计算使用率，分页提交量不冒充 Linux swap。
func windowsMemory(ctx context.Context) ([]Observation, error) {
	memory, err := mem.VirtualMemoryWithContext(hostsource.Context(ctx))
	if err != nil {
		return nil, err
	}
	observations, err := physicalMemory(memory)
	if err != nil {
		return nil, err
	}
	return append(observations, Missing("memory_swap_used_bytes", "UNSUPPORTED")), ctx.Err()
}

// windowsDisks 保留卷身份检查，通过库读取已登记卷容量；NTFS inode 明确缺失。
func windowsDisks(ctx context.Context, mounts []config.Mount) ([]Observation, error) {
	observations := []Observation{}
	for _, mount := range mounts {
		if err := verifyWindowsMount(mount); err != nil {
			return nil, err
		}
		usage, err := windowsDiskUsage(ctx, mount.Path)
		if err != nil {
			return nil, err
		}
		capacity, err := diskCapacity(usage, mount)
		if err != nil {
			return nil, err
		}
		inode := Missing("disk_inode_utilization_percent", "UNSUPPORTED")
		inode.Dimension, inode.Alias = "mount", mount.Alias
		observations = append(observations, append(capacity, inode)...)
	}
	return observations, ctx.Err()
}

// windowsDiskUsage 补充调用账户可用量；库的 Free 是卷空闲量，不能替代配额约束下的 available。
func windowsDiskUsage(ctx context.Context, mountPath string) (*disk.UsageStat, error) {
	usage, err := disk.UsageWithContext(hostsource.Context(ctx), mountPath)
	if err != nil {
		return nil, err
	}
	path, err := windows.UTF16PtrFromString(mountPath)
	if err != nil {
		return nil, err
	}
	var available uint64
	if err := windows.GetDiskFreeSpaceEx(path, &available, nil, nil); err != nil {
		return nil, err
	}
	usage.Free = available
	return usage, nil
}

// verifyWindowsMount 只接受预登记卷序列号，通用容量库不能扩大映射授权。
func verifyWindowsMount(mount config.Mount) error {
	path, err := windows.UTF16PtrFromString(mount.Path)
	if err != nil {
		return err
	}
	var volumeName [windows.MAX_PATH]uint16
	if windows.GetVolumeNameForVolumeMountPoint(path, &volumeName[0], uint32(len(volumeName))) != nil {
		return errors.New("MAPPING_CHANGED")
	}
	var serial uint32
	if err := windows.GetVolumeInformation(path, nil, 0, &serial, nil, nil, nil, 0); err != nil {
		return err
	}
	if fmt.Sprintf("%08X", serial) != mount.DeviceIdentity {
		return errors.New("MAPPING_CHANGED")
	}
	return nil
}

// windowsNetworks 按批准接口读取原生累计量；库会查询全部接口，可能被无关接口故障连带中断。
func windowsNetworks(ctx context.Context, networks []config.Network, previous map[string]networkCounter) ([]Observation, error) {
	counters, err := windowsNetworkCounters(networks)
	if err != nil {
		return nil, err
	}
	observations, err := registeredNetworks(networks, counters, previous)
	if err != nil {
		return nil, err
	}
	return observations, ctx.Err()
}

// windowsNetworkCounters 复用 x/sys 的类型化 API，禁止通用库自动枚举扩大来源及故障范围。
func windowsNetworkCounters(networks []config.Network) (map[string]gpnet.IOCountersStat, error) {
	counters := make(map[string]gpnet.IOCountersStat)
	for _, network := range networks {
		for _, name := range network.Interfaces {
			adapter, err := net.InterfaceByName(name)
			if err != nil || adapter.HardwareAddr.String() != network.InterfaceIdentities[name] {
				return nil, errors.New("MAPPING_CHANGED")
			}
			row := windows.MibIfRow2{InterfaceIndex: uint32(adapter.Index)}
			if err := windows.GetIfEntry2Ex(windows.MibIfEntryNormal, &row); err != nil {
				return nil, err
			}
			counters[name] = gpnet.IOCountersStat{Name: name, BytesRecv: row.InOctets, BytesSent: row.OutOctets, Errin: row.InErrors, Errout: row.OutErrors}
		}
	}
	return counters, nil
}
