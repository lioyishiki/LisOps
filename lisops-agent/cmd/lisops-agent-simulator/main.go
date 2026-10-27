// lisops-agent-simulator 使用十份独立身份运行连接基线或显式选择的心跳压测。
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"log/slog"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/agent"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/connection"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/metrics"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

// manifest 保存十个独立探针配置文件路径，供模拟器批量准备身份。
type manifest struct {
	AgentConfigFiles []string `json:"agentConfigFiles"`
}

// options 保存模拟器的清单路径、心跳模式与运行时长。
type options struct {
	manifest string
	profile  string
	duration time.Duration
}

// simulation 协调多个探针工作协程、错误回收与运行快照输出。
type simulation struct {
	clients  []*connection.Client
	profile  string
	workers  sync.WaitGroup
	failures chan error
	encoder  *json.Encoder
}

// main 模拟器进程入口，统一记录失败并向调用脚本返回退出码。
func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stderr, nil))
	if err := run(logger); err != nil {
		logger.Error("simulator failed", "code", err.Error())
		os.Exit(1)
	}
}

// run 选择基线或独立压测模式，在全部身份准备完成后开始计算运行时长。
func run(logger *slog.Logger) error {
	requested := parseOptions()
	if requested.profile != "baseline" && requested.profile != "stress-1hz" && requested.profile != "metrics-fixture" {
		return errors.New("SIMULATOR_PROFILE_INVALID")
	}
	if requested.duration <= 0 {
		requested.duration = 30 * time.Minute
		if requested.profile == "stress-1hz" {
			requested.duration = 10 * time.Minute
		}
	}
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	clients, err := prepareClients(ctx, requested, logger)
	if err != nil {
		return err
	}
	defer closeClients(clients)
	// 身份创建和持久化不计入基线或压测时长，避免实际连接观测窗口被缩短。
	ctx, end := context.WithTimeout(ctx, requested.duration)
	defer end()
	return runClients(ctx, clients, requested)
}

// parseOptions 读取清单、运行模式和时长参数，供模拟器启动时统一校验。
func parseOptions() options {
	manifestPath := flag.String("configs", "", "JSON manifest with protected agent config file paths")
	profile := flag.String("profile", "baseline", "baseline (10s), stress-1hz (1s simulator only), or metrics-fixture (20 synthetic series/15s)")
	duration := flag.Duration("duration", 0, "duration; defaults30m baseline/10m stress")
	flag.Parse()
	return options{manifest: *manifestPath, profile: *profile, duration: *duration}
}

// prepareClients 为十份配置分别加载或注册身份，准备失败时释放已创建客户端的空闲连接。
func prepareClients(ctx context.Context, requested options, logger *slog.Logger) ([]*connection.Client, error) {
	paths, err := configPaths(requested.manifest)
	if err != nil {
		return nil, err
	}
	clients := make([]*connection.Client, 0, 10)
	for _, path := range paths {
		configuration, err := config.Load(path)
		if err != nil {
			closeClients(clients)
			return nil, err
		}
		client, err := agent.NewClient(ctx, configuration, logger)
		if err != nil {
			closeClients(clients)
			return nil, err
		}
		client.Evidence = nil
		client.Basic.Capabilities = []string{"BASIC_INFO", "HEARTBEAT"}
		if requested.profile == "metrics-fixture" {
			client.Metrics.Collector = &metricsFixture{}
			client.Basic.Capabilities = append(client.Basic.Capabilities, "METRICS")
		} else {
			client.Metrics = nil
		}
		clients = append(clients, client)
	}
	if err := distinctIdentities(clients); err != nil {
		closeClients(clients)
		return nil, err
	}
	return clients, nil
}

// metricsFixture 只用于显式模拟器画像，不作为生产 OS 采集失败时的替代。
type metricsFixture struct{ round uint64 }

// Collect 固定生成二十条合法模拟系列，新增真实速率目录不会改变容量画像分母。
func (fixture *metricsFixture) Collect(ctx context.Context) metrics.Collection {
	if ctx.Err() != nil {
		return metrics.Collection{Unavailable: map[string]string{"fixture": "CANCELED"}}
	}
	fixture.round++
	semantics := []struct {
		name   string
		number float64
	}{{"cpu_utilization_percent", 40}, {"cpu_load1", 0.5}, {"cpu_load5", 0.4}, {"cpu_load15", 0.3}, {"cpu_logical_cores", 4}, {"memory_total_bytes", 8 * 1024 * 1024 * 1024}, {"memory_used_bytes", 3 * 1024 * 1024 * 1024}, {"memory_available_bytes", 5 * 1024 * 1024 * 1024}, {"memory_utilization_percent", 37.5}, {"memory_swap_used_bytes", 0}, {"disk_total_bytes", 100 * 1024 * 1024 * 1024}, {"disk_used_bytes", 50 * 1024 * 1024 * 1024}, {"disk_available_bytes", 50 * 1024 * 1024 * 1024}, {"disk_utilization_percent", 50}, {"disk_inode_utilization_percent", 1}, {"network_receive_bytes_total", float64(fixture.round) * 1024}, {"network_transmit_bytes_total", float64(fixture.round) * 512}, {"network_receive_errors_total", 0}, {"network_transmit_errors_total", 0}, {"uptime_seconds", float64(fixture.round) * 15}}
	observations := make([]metrics.Observation, 0, 20)
	for _, semantic := range semantics {
		observation := metrics.Gauge(semantic.name, semantic.number)
		if strings.HasPrefix(semantic.name, "disk_") {
			observation.Dimension, observation.Alias = "mount", "root"
		}
		if strings.HasPrefix(semantic.name, "network_") {
			observation.Dimension, observation.Alias = "device", "aggregate"
		}
		observations = append(observations, observation)
	}
	return metrics.Collection{Observations: observations, Unavailable: map[string]string{}}
}

// configPaths 严格读取恰好十项的模拟器清单，并按清单目录解析相对配置路径。
func configPaths(manifestPath string) ([]string, error) {
	encoded, err := os.ReadFile(manifestPath)
	var requested manifest
	if err != nil || len(encoded) > 65536 || strictjson.Decode(encoded, &requested) != nil || len(requested.AgentConfigFiles) != 10 {
		return nil, errors.New("SIMULATOR_REQUIRES_TEN_CONFIGS")
	}
	for index, path := range requested.AgentConfigFiles {
		if !filepath.IsAbs(path) {
			requested.AgentConfigFiles[index] = filepath.Join(filepath.Dir(manifestPath), path)
		}
	}
	return requested.AgentConfigFiles, nil
}

// distinctIdentities 拒绝重复的探针身份，确保并发模拟代表十个独立探针。
func distinctIdentities(clients []*connection.Client) error {
	identities := make(map[string]bool)
	for _, client := range clients {
		if identities[client.Identity.AgentID] {
			return errors.New("SIMULATOR_IDENTITIES_MUST_BE_DISTINCT")
		}
		identities[client.Identity.AgentID] = true
	}
	return nil
}

// closeClients 释放本次模拟所创建 HTTP 客户端的空闲连接。
func closeClients(clients []*connection.Client) {
	for _, client := range clients {
		client.HTTPClient.CloseIdleConnections()
	}
}

// runClients 启动全部模拟探针并收集统计，返回前取消工作并等待所有协程结束。
func runClients(ctx context.Context, clients []*connection.Client, requested options) error {
	ctx, cancel := context.WithCancel(ctx)
	run := simulation{clients: clients, profile: requested.profile, failures: make(chan error, len(clients)), encoder: json.NewEncoder(os.Stdout)}
	defer func() { cancel(); run.workers.Wait() }()
	run.start(ctx)
	return run.collect(ctx)
}

// start 按选定模式并发运行探针；每秒心跳只允许用于显式选择的压测模式。
func (run *simulation) start(ctx context.Context) {
	for _, client := range run.clients {
		run.workers.Go(func() {
			if run.profile == "stress-1hz" {
				run.failures <- client.RunStress(ctx)
			} else {
				run.failures <- client.Run(ctx)
			}
		})
	}
}

// collect 每五秒输出运行快照，并在运行上下文结束后进入统一收尾。
func (run *simulation) collect(ctx context.Context) error {
	ticker := time.NewTicker(5 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return run.stop()
		case <-ticker.C:
			if err := run.encoder.Encode(snapshot(run.clients, run.profile, "running")); err != nil {
				return err
			}
		}
	}
}

// stop 等待探针停止，汇总工作错误并输出最终停止快照。
func (run *simulation) stop() error {
	run.workers.Wait()
	close(run.failures)
	for err := range run.failures {
		if err != nil {
			return err
		}
	}
	closeClients(run.clients)
	return run.encoder.Encode(snapshot(run.clients, run.profile, "stopped"))
}

// snapshot 采集各探针的原子计数，生成带 UTC 时间和运行模式的资源观测记录。
func snapshot(clients []*connection.Client, profile, state string) any {
	counts := make([]connection.Snapshot, 0, len(clients))
	for _, client := range clients {
		counts = append(counts, client.Statistics.Snapshot())
	}
	return struct {
		Time    string                `json:"time"`
		Profile string                `json:"profile"`
		State   string                `json:"state"`
		Agents  []connection.Snapshot `json:"agents"`
	}{time.Now().UTC().Format(time.RFC3339Nano), profile, state, counts}
}
