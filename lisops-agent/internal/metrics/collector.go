package metrics

import (
	"context"
	"strings"
	"sync"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
)

// Collector 对每个来源使用独立单飞隔离，阻塞来源不会累积无限协程。
type Collector struct {
	configuration config.Metrics
	sources       []*source
}

// source 维护单个系统来源的串行状态；超时后旧调用完成前不再启动同源采集。
type source struct {
	name        string
	collect     func(context.Context) ([]Observation, error)
	busy        chan struct{}
	unavailable []Observation
}

// cpuBaseline 同时保存累计计数和实际逻辑核数，热插拔后必须重建差分基线。
type cpuBaseline struct {
	counters [2]uint64
	cores    int
}

// Collection 保存一轮真实观测及缺失来源，错误不会被转成成功零值。
type Collection struct {
	Observations []Observation
	Unavailable  map[string]string
}

// NewCollector 按已登记映射构建当前平台的 CPU、内存、磁盘和网络来源。
func NewCollector(configuration config.Metrics) *Collector {
	collector := &Collector{configuration: configuration}
	for name, callback := range platformSources(configuration) {
		collector.sources = append(collector.sources, &source{name: name, collect: callback, busy: make(chan struct{}, 1), unavailable: unavailableObservations(name, configuration)})
	}
	return collector
}

// Collect 并行隔离各来源并各限时两秒，一轮由共同上下文约束到十秒以内。
func (collector *Collector) Collect(ctx context.Context) Collection {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	collected := Collection{Unavailable: make(map[string]string)}
	var lock sync.Mutex
	var waiting sync.WaitGroup
	for _, origin := range collector.sources {
		waiting.Add(1)
		go func(origin *source) {
			defer waiting.Done()
			observations, failure := origin.read(ctx)
			lock.Lock()
			defer lock.Unlock()
			if failure != "" {
				collected.Unavailable[origin.name] = failure
				for _, missing := range origin.unavailable {
					missing.Quality = failure
					collected.Observations = append(collected.Observations, missing)
				}
			} else {
				collected.Observations = append(collected.Observations, observations...)
			}
		}(origin)
	}
	waiting.Wait()
	return collected
}

// unavailableObservations 为已登记系列生成明确缺值，来源故障不能被误画为零。
func unavailableObservations(source string, configuration config.Metrics) []Observation {
	observations := []Observation{}
	for _, definition := range Catalog() {
		if !strings.HasPrefix(definition.Name, "lisops_host_"+source+"_") && !(source == "cpu" && definition.Name == "lisops_host_uptime_seconds_v1") {
			continue
		}
		observation := Observation{Metric: definition.Name, Dimension: definition.Dimension, Quality: "UNAVAILABLE"}
		if definition.Dimension == "mount" {
			for _, mount := range configuration.Mounts {
				missing := observation
				missing.Alias = mount.Alias
				observations = append(observations, missing)
			}
		} else if definition.Dimension == "device" {
			for _, network := range configuration.Networks {
				missing := observation
				missing.Alias = network.Alias
				observations = append(observations, missing)
			}
		} else {
			observations = append(observations, observation)
		}
	}
	return observations
}

// read 限制一次同源调用并捕获采集器 panic，超时后仍占用隔离槽直到底层返回。
func (origin *source) read(ctx context.Context) ([]Observation, string) {
	select {
	case origin.busy <- struct{}{}:
	default:
		return nil, "COLLECTOR_BUSY"
	}
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	completed := make(chan collectionResult, 1)
	go origin.invoke(ctx, completed)
	select {
	case collected := <-completed:
		return collected.observations, collected.failure
	case <-ctx.Done():
		return nil, "COLLECTOR_TIMEOUT"
	}
}

// collectionResult 在隔离协程和调度器间传递值或固定失败原因。
type collectionResult struct {
	observations []Observation
	failure      string
}

// invoke 确保 panic 与错误均成为固定质量原因，并最终释放同源槽。
func (origin *source) invoke(ctx context.Context, completed chan<- collectionResult) {
	defer func() {
		<-origin.busy
		if recover() != nil {
			completed <- collectionResult{failure: "COLLECTOR_PANIC"}
		}
	}()
	observations, err := origin.collect(ctx)
	if err != nil {
		failure := "COLLECTOR_UNAVAILABLE"
		switch err.Error() {
		case "MAPPING_CHANGED", "DISK_FILESYSTEM_REJECTED", "NETWORK_IDENTITY_UNAVAILABLE":
			failure = err.Error()
		}
		completed <- collectionResult{failure: failure}
		return
	}
	completed <- collectionResult{observations: observations}
}

// DeltaPercent 从累计 CPU 时间差计算整机利用率，首样本、回退和零分母均明确缺值。
func DeltaPercent(previous, current [2]uint64) *float64 {
	if previous[0] == 0 || current[0] <= previous[0] || current[1] < previous[1] {
		return nil
	}
	total, idle := current[0]-previous[0], current[1]-previous[1]
	if idle > total {
		return nil
	}
	percent := 100 * float64(total-idle) / float64(total)
	return &percent
}

// percentObservation 保留首次或重置质量信息，不生成虚假 CPU 零点。
func percentObservation(semantic string, number *float64) Observation {
	if number == nil {
		return Missing(semantic, "INSUFFICIENT_SAMPLE")
	}
	return Gauge(semantic, *number)
}

// cpuObservation 区分首次样本与累计量或逻辑核数变化，重置不能被当作真实零值。
func cpuObservation(previous, current [2]uint64, coresChanged bool) Observation {
	if previous[0] != 0 && (coresChanged || current[0] <= previous[0] || current[1] < previous[1]) {
		return Missing("cpu_utilization_percent", "COUNTER_RESET")
	}
	return percentObservation("cpu_utilization_percent", DeltaPercent(previous, current))
}
