package metrics

import (
	"context"
	"errors"
	"fmt"
	"net"
	"runtime"
	"time"
	"unsafe"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"golang.org/x/sys/windows"
)

var kernel32 = windows.NewLazySystemDLL("kernel32.dll")
var getSystemTimes = kernel32.NewProc("GetSystemTimes")
var globalMemoryStatus = kernel32.NewProc("GlobalMemoryStatusEx")
var getTickCount64 = kernel32.NewProc("GetTickCount64")

// memoryStatus 对应 Win32 MEMORYSTATUSEX，物理内存和分页文件值保持操作系统定义。
type memoryStatus struct {
	Length, Load                                                                                                          uint32
	TotalPhysical, AvailablePhysical, TotalPageFile, AvailablePageFile, TotalVirtual, AvailableVirtual, AvailableExtended uint64
}

// platformSources 使用只读 Win32 API，Linux load 与 inode 指标明确不可用。
func platformSources(configuration config.Metrics) map[string]func(context.Context) ([]Observation, error) {
	var previousCPU [2]uint64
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

// windowsCPU 以 GetSystemTimes 累计差分计算整机占比，不伪造 Linux load。
func windowsCPU(ctx context.Context, previous *[2]uint64) ([]Observation, error) {
	var idle, kernel, user windows.Filetime
	ok, _, _ := getSystemTimes.Call(uintptr(unsafe.Pointer(&idle)), uintptr(unsafe.Pointer(&kernel)), uintptr(unsafe.Pointer(&user)))
	if ok == 0 {
		return nil, errors.New("CPU_COUNTER_UNAVAILABLE")
	}
	current := [2]uint64{filetimeTicks(kernel) + filetimeTicks(user), filetimeTicks(idle)}
	observations := []Observation{cpuObservation(*previous, current, false), Gauge("cpu_logical_cores", float64(runtime.NumCPU())), Missing("cpu_load1", "UNSUPPORTED"), Missing("cpu_load5", "UNSUPPORTED"), Missing("cpu_load15", "UNSUPPORTED")}
	*previous = current
	ticks, _, _ := getTickCount64.Call()
	observations = append(observations, Gauge("uptime_seconds", float64(ticks)/1000))
	return observations, ctx.Err()
}

// filetimeTicks 保持 FILETIME 的无符号累计 100ns 单位。
func filetimeTicks(stamp windows.Filetime) uint64 {
	return uint64(stamp.HighDateTime)<<32 | uint64(stamp.LowDateTime)
}

// windowsMemory 从物理可用内存计算使用率，分页提交量不冒充 Linux swap。
func windowsMemory(ctx context.Context) ([]Observation, error) {
	status := memoryStatus{}
	status.Length = uint32(unsafe.Sizeof(status))
	ok, _, _ := globalMemoryStatus.Call(uintptr(unsafe.Pointer(&status)))
	if ok == 0 || status.TotalPhysical == 0 || status.AvailablePhysical > status.TotalPhysical {
		return nil, errors.New("MEMORY_COUNTER_UNAVAILABLE")
	}
	used := status.TotalPhysical - status.AvailablePhysical
	return []Observation{Gauge("memory_total_bytes", float64(status.TotalPhysical)), Gauge("memory_available_bytes", float64(status.AvailablePhysical)), Gauge("memory_used_bytes", float64(used)), Gauge("memory_utilization_percent", 100*float64(used)/float64(status.TotalPhysical)), Missing("memory_swap_used_bytes", "UNSUPPORTED")}, ctx.Err()
}

// windowsDisks 验证卷序列号后读取已登记卷容量，NTFS inode 指标明确缺失。
func windowsDisks(ctx context.Context, mounts []config.Mount) ([]Observation, error) {
	observations := []Observation{}
	for _, mount := range mounts {
		path, err := windows.UTF16PtrFromString(mount.Path)
		if err != nil {
			return nil, err
		}
		var volumeName [windows.MAX_PATH]uint16
		if windows.GetVolumeNameForVolumeMountPoint(path, &volumeName[0], uint32(len(volumeName))) != nil {
			return nil, errors.New("MAPPING_CHANGED")
		}
		var serial uint32
		if err := windows.GetVolumeInformation(path, nil, 0, &serial, nil, nil, nil, 0); err != nil {
			return nil, err
		}
		if fmt.Sprintf("%08X", serial) != mount.DeviceIdentity {
			return nil, errors.New("MAPPING_CHANGED")
		}
		var available, total, free uint64
		if err := windows.GetDiskFreeSpaceEx(path, &available, &total, &free); err != nil || total == 0 || free > total {
			return nil, errors.New("DISK_CAPACITY_UNAVAILABLE")
		}
		for _, observation := range []Observation{Gauge("disk_total_bytes", float64(total)), Gauge("disk_used_bytes", float64(total-free)), Gauge("disk_available_bytes", float64(available)), Gauge("disk_utilization_percent", 100*float64(total-free)/float64(total)), Missing("disk_inode_utilization_percent", "UNSUPPORTED")} {
			observation.Dimension, observation.Alias = "mount", mount.Alias
			observations = append(observations, observation)
		}
	}
	return observations, ctx.Err()
}

// windowsNetworks 按登记接口名读取 MIB_IF_ROW2，不自动扩大允许接口集合。
func windowsNetworks(ctx context.Context, networks []config.Network, previous map[string]networkCounter) ([]Observation, error) {
	observations := []Observation{}
	for _, network := range networks {
		current := networkCounter{at: time.Now()}
		for _, name := range network.Interfaces {
			adapter, err := net.InterfaceByName(name)
			if err != nil {
				return nil, err
			}
			if adapter.HardwareAddr.String() != network.InterfaceIdentities[name] {
				return nil, errors.New("MAPPING_CHANGED")
			}
			row := windows.MibIfRow2{InterfaceIndex: uint32(adapter.Index)}
			if err := windows.GetIfEntry2Ex(0, &row); err != nil {
				return nil, err
			}
			current.receive += row.InOctets
			current.transmit += row.OutOctets
			current.receiveErrors += row.InErrors
			current.transmitErrors += row.OutErrors
		}
		observations = append(observations, networkObservations(network.Alias, previous[network.Alias], current)...)
		previous[network.Alias] = current
	}
	return observations, ctx.Err()
}
