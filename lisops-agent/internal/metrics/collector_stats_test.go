package metrics

import (
	"context"
	"math"
	"testing"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/shirou/gopsutil/v4/disk"
	"github.com/shirou/gopsutil/v4/mem"
	gpnet "github.com/shirou/gopsutil/v4/net"
)

// TestLibraryMemoryAndDiskSemantics 验证库默认 used 与百分比分母不能替代项目指标定义。
func TestLibraryMemoryAndDiskSemantics(t *testing.T) {
	memory, err := physicalMemory(&mem.VirtualMemoryStat{Total: 1000, Available: 400, Used: 900})
	if err != nil || *memory[2].Value != 600 || *memory[3].Value != 60 {
		t.Fatal("memory must use total minus available", err)
	}
	capacity, err := diskCapacity(&disk.UsageStat{Total: 1000, Used: 400, Free: 100, UsedPercent: 80}, config.Mount{Alias: "root"})
	if err != nil || *capacity[3].Value != 40 || capacity[3].Alias != "root" {
		t.Fatal("disk must divide by total capacity", err)
	}
}

// TestLibraryCounterBoundaries 验证库返回的异常累计量和容量不能变成有效零值。
func TestLibraryCounterBoundaries(t *testing.T) {
	for _, total := range []float64{-1, math.NaN(), math.Inf(1), float64(math.MaxUint64)} {
		if _, err := cpuCounterPair(total, 0); err == nil {
			t.Fatal("invalid CPU counter accepted")
		}
	}
	if _, err := physicalMemory(&mem.VirtualMemoryStat{Total: 1, Available: 2}); err == nil {
		t.Fatal("invalid memory accepted")
	}
	if _, err := diskCapacity(&disk.UsageStat{Total: 1, Used: 2}, config.Mount{}); err == nil {
		t.Fatal("invalid disk accepted")
	}
}

// TestLibraryNetworkAllowlist 验证多接口累计量映射及未登记接口隔离，空配置不读取网络来源。
func TestLibraryNetworkAllowlist(t *testing.T) {
	networks := []config.Network{{Alias: "approved", Interfaces: []string{"a", "b"}}}
	readings := map[string]gpnet.IOCountersStat{"a": {BytesRecv: 10, BytesSent: 20, Errin: 3, Errout: 4}, "b": {BytesRecv: 1, BytesSent: 2}, "extra": {BytesRecv: 99999}}
	previous := make(map[string]networkCounter)
	if _, err := registeredNetworks(networks, readings, previous); err != nil {
		t.Fatal(err)
	}
	if previous["approved"].receive != 11 || previous["approved"].transmit != 22 || previous["approved"].receiveErrors != 3 || previous["approved"].transmitErrors != 4 {
		t.Fatal("registered network mapping changed")
	}
	delete(readings, "a")
	if _, err := registeredNetworks(networks, readings, previous); err == nil || err.Error() != "NETWORK_IDENTITY_UNAVAILABLE" {
		t.Fatal("missing registered interface accepted")
	}
	if observations, err := systemNetworks(context.Background(), nil, previous); err != nil || len(observations) != 0 {
		t.Fatal("empty network mapping collected interfaces")
	}
}
