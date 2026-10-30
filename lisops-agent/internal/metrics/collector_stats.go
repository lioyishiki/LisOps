package metrics

import (
	"context"
	"errors"
	"math"
	"net"
	"runtime"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/hostsource"
	"github.com/shirou/gopsutil/v4/cpu"
	"github.com/shirou/gopsutil/v4/disk"
	"github.com/shirou/gopsutil/v4/mem"
	gpnet "github.com/shirou/gopsutil/v4/net"
)

// systemCPU 读取累计时间与实际逻辑核数，不使用库内置的阻塞百分比采样。
func systemCPU(ctx context.Context) (cpu.TimesStat, int, error) {
	ctx = hostsource.Context(ctx)
	times, err := cpu.TimesWithContext(ctx, false)
	if err != nil || len(times) != 1 {
		return cpu.TimesStat{}, 0, errors.New("CPU_COUNTER_UNAVAILABLE")
	}
	cores, err := logicalCPUCount(ctx)
	if err != nil || cores <= 0 {
		return cpu.TimesStat{}, 0, errors.New("CPU_COUNTER_UNAVAILABLE")
	}
	return times[0], cores, nil
}

// logicalCPUCount 在 Linux 按实际在线计数行检测热插拔，不采用 cpuinfo 中可能不同的核数口径。
func logicalCPUCount(ctx context.Context) (int, error) {
	if runtime.GOOS == "linux" {
		cores, err := cpu.TimesWithContext(ctx, true)
		return len(cores), err
	}
	return cpu.CountsWithContext(ctx, true)
}

// cpuCounterPair 将库的秒数统一为 100ns 累计量，继续复用原差分及回退判定。
func cpuCounterPair(total, idle float64) ([2]uint64, error) {
	for _, seconds := range []float64{total, idle} {
		if seconds < 0 || math.IsNaN(seconds) || math.IsInf(seconds, 0) || seconds >= float64(math.MaxUint64)/1e7 {
			return [2]uint64{}, errors.New("CPU_COUNTER_INVALID")
		}
	}
	if idle > total {
		return [2]uint64{}, errors.New("CPU_COUNTER_INVALID")
	}
	return [2]uint64{uint64(math.Round(total * 1e7)), uint64(math.Round(idle * 1e7))}, nil
}

// physicalMemory 按 total-available 口径生成内存观测，不采用库的不同 used 定义。
func physicalMemory(memory *mem.VirtualMemoryStat) ([]Observation, error) {
	if memory.Total == 0 || memory.Available > memory.Total {
		return nil, errors.New("MEMORY_COUNTER_INVALID")
	}
	used := memory.Total - memory.Available
	return []Observation{Gauge("memory_total_bytes", float64(memory.Total)), Gauge("memory_available_bytes", float64(memory.Available)), Gauge("memory_used_bytes", float64(used)), Gauge("memory_utilization_percent", 100*float64(used)/float64(memory.Total))}, nil
}

// diskCapacity 保留 used/total 分母，不能采用库的 used/(used+available) 默认百分比。
func diskCapacity(usage *disk.UsageStat, mount config.Mount) ([]Observation, error) {
	if usage.Total == 0 || usage.Used > usage.Total || usage.Free > usage.Total {
		return nil, errors.New("DISK_CAPACITY_UNAVAILABLE")
	}
	observations := []Observation{Gauge("disk_total_bytes", float64(usage.Total)), Gauge("disk_used_bytes", float64(usage.Used)), Gauge("disk_available_bytes", float64(usage.Free)), Gauge("disk_utilization_percent", 100*float64(usage.Used)/float64(usage.Total))}
	for index := range observations {
		observations[index].Dimension, observations[index].Alias = "mount", mount.Alias
	}
	return observations, nil
}

// systemNetworks 只发布登记接口，原始累计量交库读取，差分和重置语义仍由项目负责。
func systemNetworks(ctx context.Context, networks []config.Network, previous map[string]networkCounter) ([]Observation, error) {
	if len(networks) == 0 {
		return []Observation{}, ctx.Err()
	}
	if err := verifyNetworkMappings(networks); err != nil {
		return nil, err
	}
	readings, err := gpnet.IOCountersWithContext(hostsource.Context(ctx), true)
	if err != nil {
		return nil, err
	}
	counters := make(map[string]gpnet.IOCountersStat, len(readings))
	for _, reading := range readings {
		counters[reading.Name] = reading
	}
	return registeredNetworks(networks, counters, previous)
}

// verifyNetworkMappings 在读取累计量前核对名称和 MAC，禁止自动扩大登记集合。
func verifyNetworkMappings(networks []config.Network) error {
	for _, network := range networks {
		for _, name := range network.Interfaces {
			adapter, err := net.InterfaceByName(name)
			if err != nil || adapter.HardwareAddr.String() != network.InterfaceIdentities[name] {
				return errors.New("MAPPING_CHANGED")
			}
		}
	}
	return nil
}

// registeredNetworks 将批准接口聚合为固定别名，并保持单调采样时间和缺失规则。
func registeredNetworks(networks []config.Network, counters map[string]gpnet.IOCountersStat, previous map[string]networkCounter) ([]Observation, error) {
	observations := []Observation{}
	for _, network := range networks {
		current, err := registeredNetworkCounter(network, counters)
		if err != nil {
			return nil, err
		}
		observations = append(observations, networkObservations(network.Alias, previous[network.Alias], current)...)
		previous[network.Alias] = current
	}
	return observations, nil
}

// registeredNetworkCounter 只合并批准接口的四种累计量，不让库的自动枚举扩大标签集合。
func registeredNetworkCounter(network config.Network, counters map[string]gpnet.IOCountersStat) (networkCounter, error) {
	current := networkCounter{at: time.Now()}
	for _, name := range network.Interfaces {
		counter, exists := counters[name]
		if !exists {
			return networkCounter{}, errors.New("NETWORK_IDENTITY_UNAVAILABLE")
		}
		current.receive += counter.BytesRecv
		current.transmit += counter.BytesSent
		current.receiveErrors += counter.Errin
		current.transmitErrors += counter.Errout
	}
	return current, nil
}
