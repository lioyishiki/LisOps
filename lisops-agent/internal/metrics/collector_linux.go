package metrics

import (
	"context"
	"errors"
	"fmt"
	"math"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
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

// linuxCPU 读取聚合 CPU、load 与 uptime；CPU 核数变化时丢弃差分样本。
func linuxCPU(ctx context.Context, previous *cpuBaseline) ([]Observation, error) {
	encoded, err := os.ReadFile("/proc/stat")
	if err != nil {
		return nil, err
	}
	current, cores, err := parseLinuxCPU(string(encoded))
	if err != nil {
		return nil, err
	}
	observations := []Observation{cpuObservation(previous.counters, current, previous.cores != cores), Gauge("cpu_logical_cores", float64(cores))}
	*previous = cpuBaseline{counters: current, cores: cores}
	load, _ := os.ReadFile("/proc/loadavg")
	observations = append(observations, parseLinuxLoads(string(load))...)
	up, _ := os.ReadFile("/proc/uptime")
	observations = append(observations, linuxUptime(string(up)))
	return observations, ctx.Err()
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

// parseLinuxCPU 排除 guest 重复计账，并统计实际逻辑核数供热插拔重置。
func parseLinuxCPU(encoded string) ([2]uint64, int, error) {
	var counters [2]uint64
	cores := 0
	for _, line := range strings.Split(encoded, "\n") {
		fields := strings.Fields(line)
		if len(fields) == 0 {
			continue
		}
		if fields[0] != "cpu" {
			if strings.HasPrefix(fields[0], "cpu") {
				cores++
			}
			continue
		}
		if len(fields) < 5 {
			return counters, 0, errors.New("CPU_COUNTER_INVALID")
		}
		for index := 1; index < len(fields) && index <= 8; index++ {
			ticks, err := strconv.ParseUint(fields[index], 10, 64)
			if err != nil {
				return counters, 0, err
			}
			counters[0] += ticks
			if index == 4 || index == 5 {
				counters[1] += ticks
			}
		}
	}
	if cores == 0 {
		cores = runtime.NumCPU()
	}
	return counters, cores, nil
}

// linuxMemory 使用 MemAvailable 计算已用内存，不将缓存全部视为不可用。
func linuxMemory(ctx context.Context) ([]Observation, error) {
	encoded, err := os.ReadFile("/proc/meminfo")
	if err != nil {
		return nil, err
	}
	values := make(map[string]uint64)
	for _, line := range strings.Split(string(encoded), "\n") {
		fields := strings.Fields(line)
		if len(fields) < 2 {
			continue
		}
		number, err := strconv.ParseUint(fields[1], 10, 64)
		if err != nil {
			return nil, err
		}
		values[strings.TrimSuffix(fields[0], ":")] = number * 1024
	}
	total, available := values["MemTotal"], values["MemAvailable"]
	if total == 0 || available > total || values["SwapFree"] > values["SwapTotal"] {
		return nil, errors.New("MEMORY_COUNTER_INVALID")
	}
	if _, known := values["MemAvailable"]; !known {
		return nil, errors.New("MEMORY_AVAILABLE_UNAVAILABLE")
	}
	return []Observation{Gauge("memory_total_bytes", float64(total)), Gauge("memory_available_bytes", float64(available)), Gauge("memory_used_bytes", float64(total-available)), Gauge("memory_utilization_percent", 100*float64(total-available)/float64(total)), Gauge("memory_swap_used_bytes", float64(values["SwapTotal"]-values["SwapFree"]))}, ctx.Err()
}

// linuxDisks 核对已登记路径的真实设备号并读取 statfs，身份变化立即停止该挂载。
func linuxDisks(ctx context.Context, mounts []config.Mount) ([]Observation, error) {
	observations := []Observation{}
	for _, mount := range mounts {
		if !registeredLinuxMount(mount) {
			return nil, errors.New("MAPPING_CHANGED")
		}
		canonical, canonicalErr := filepath.EvalSymlinks(mount.Path)
		if canonicalErr != nil || canonical != filepath.Clean(mount.Path) {
			return nil, errors.New("MAPPING_CHANGED")
		}
		var identity unix.Stat_t
		var capacity unix.Statfs_t
		if err := unix.Stat(mount.Path, &identity); err != nil {
			return nil, err
		}
		device := fmt.Sprintf("%d:%d", unix.Major(uint64(identity.Dev)), unix.Minor(uint64(identity.Dev)))
		if device != mount.DeviceIdentity {
			return nil, errors.New("MAPPING_CHANGED")
		}
		if err := unix.Statfs(mount.Path, &capacity); err != nil {
			return nil, err
		}
		switch capacity.Type {
		case unix.PROC_SUPER_MAGIC, unix.SYSFS_MAGIC, unix.CGROUP_SUPER_MAGIC, unix.CGROUP2_SUPER_MAGIC, unix.DEVPTS_SUPER_MAGIC, unix.DEBUGFS_MAGIC, unix.TRACEFS_MAGIC, unix.SECURITYFS_MAGIC:
			return nil, errors.New("DISK_FILESYSTEM_REJECTED")
		}
		if capacity.Blocks == 0 {
			return nil, errors.New("DISK_CAPACITY_UNAVAILABLE")
		}
		total := float64(capacity.Blocks) * float64(capacity.Bsize)
		available := float64(capacity.Bavail) * float64(capacity.Bsize)
		used := float64(capacity.Blocks-capacity.Bfree) * float64(capacity.Bsize)
		for _, observation := range []Observation{Gauge("disk_total_bytes", total), Gauge("disk_used_bytes", used), Gauge("disk_available_bytes", available), Gauge("disk_utilization_percent", 100*used/total)} {
			observation.Dimension, observation.Alias = "mount", mount.Alias
			observations = append(observations, observation)
		}
		inode := Missing("disk_inode_utilization_percent", "UNAVAILABLE")
		if capacity.Files > 0 {
			inode = Gauge("disk_inode_utilization_percent", 100*float64(capacity.Files-capacity.Ffree)/float64(capacity.Files))
		}
		inode.Dimension, inode.Alias = "mount", mount.Alias
		observations = append(observations, inode)
	}
	return observations, ctx.Err()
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

// linuxNetworks 只合并登记接口并以单调时差计算速率，重置时速率缺失。
func linuxNetworks(ctx context.Context, networks []config.Network, previous map[string]networkCounter) ([]Observation, error) {
	encoded, err := os.ReadFile("/proc/net/dev")
	if err != nil {
		return nil, err
	}
	counters, err := parseLinuxNetwork(string(encoded))
	if err != nil {
		return nil, err
	}
	observations := []Observation{}
	for _, network := range networks {
		current := networkCounter{at: time.Now()}
		for _, name := range network.Interfaces {
			adapter, identityErr := net.InterfaceByName(name)
			if identityErr != nil || adapter.HardwareAddr.String() != network.InterfaceIdentities[name] {
				return nil, errors.New("MAPPING_CHANGED")
			}
			counter, exists := counters[name]
			if !exists {
				return nil, errors.New("NETWORK_IDENTITY_UNAVAILABLE")
			}
			current.receive += counter.receive
			current.transmit += counter.transmit
			current.receiveErrors += counter.receiveErrors
			current.transmitErrors += counter.transmitErrors
		}
		observations = append(observations, networkObservations(network.Alias, previous[network.Alias], current)...)
		previous[network.Alias] = current
	}
	return observations, ctx.Err()
}

// parseLinuxNetwork 解析内核固定累计量字段，不把接口名作为可自由扩展标签。
func parseLinuxNetwork(encoded string) (map[string]networkCounter, error) {
	counters := make(map[string]networkCounter)
	for _, line := range strings.Split(encoded, "\n") {
		name, raw, found := strings.Cut(line, ":")
		if !found {
			continue
		}
		fields := strings.Fields(raw)
		if len(fields) < 16 {
			return nil, errors.New("NETWORK_COUNTER_INVALID")
		}
		var numbers [4]uint64
		for index, position := range []int{0, 8, 2, 10} {
			number, err := strconv.ParseUint(fields[position], 10, 64)
			if err != nil {
				return nil, err
			}
			numbers[index] = number
		}
		counters[strings.TrimSpace(name)] = networkCounter{receive: numbers[0], transmit: numbers[1], receiveErrors: numbers[2], transmitErrors: numbers[3]}
	}
	return counters, nil
}
