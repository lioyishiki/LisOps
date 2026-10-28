package metrics

import (
	"context"
	"errors"
	"log/slog"
	"sync"
	"sync/atomic"
	"time"
)

// Runtime 在连接之外持续采集与刷盘，离线期间也保留原始点身份。
type Runtime struct {
	Collector        Sampler
	Spool            *Spool
	HostID, AgentID  string
	Logger           *slog.Logger
	once             sync.Once
	acknowledgements chan receipt
	queuedReceipts   atomic.Int64
	view             atomic.Pointer[Outbound]
	lastScheduled    time.Time
	skippedPeriods   uint64
}

// Sampler 隔离正式 OS 采集和显式模拟器 fixture，生产入口只使用 Collector。
type Sampler interface {
	Collect(context.Context) Collection
}

// Outbound 是只读内存发送视图，网络循环绝不执行磁盘写入或等待采集器。
type Outbound struct {
	Points     []Point
	Summaries  []LossSummary
	PreparedAt time.Time
}

// receipt 在有界通道中传递已由当前连接关联验证的逐点和摘要回执。
type receipt struct {
	metric  *Ack
	summary *SummaryAck
}

// initialize 为当前运行实例创建唯一有界回执通道。
func (runtime *Runtime) initialize() {
	runtime.once.Do(func() { runtime.acknowledgements = make(chan receipt, 16) })
}

// Outbound 仅返回无待提交回执的最新快照，避免磁盘确认期间重复补传已确认的头批。
func (runtime *Runtime) Outbound() *Outbound {
	if runtime.queuedReceipts.Load() != 0 {
		return nil
	}
	snapshot := runtime.view.Load()
	if snapshot == nil || time.Since(snapshot.PreparedAt) > time.Second {
		return nil
	}
	return snapshot
}

// QueueAck 只排队不写磁盘，队列满时返回错误供连接重试且保留未确认点。
func (runtime *Runtime) QueueAck(ack Ack) error {
	return runtime.queueReceipt(receipt{metric: &ack}, "METRIC_ACK_QUEUE_FULL")
}

// QueueSummaryAck 独立排队摘要接收回执，不改变指标成功计数。
func (runtime *Runtime) QueueSummaryAck(ack SummaryAck) error {
	return runtime.queueReceipt(receipt{summary: &ack}, "SUMMARY_ACK_QUEUE_FULL")
}

// queueReceipt 先屏蔽旧发送视图再排入有界回执；排队失败不遗留未完成计数。
func (runtime *Runtime) queueReceipt(acknowledged receipt, fullReason string) error {
	runtime.initialize()
	runtime.queuedReceipts.Add(1)
	select {
	case runtime.acknowledgements <- acknowledged:
		return nil
	default:
		runtime.queuedReceipts.Add(-1)
		return errors.New(fullReason)
	}
}

// Run 按固定十五秒计划采样，取消后不启动新一轮，故障返回固定原因。
func (runtime *Runtime) Run(ctx context.Context) error {
	runtime.initialize()
	ticker := time.NewTicker(15 * time.Second)
	defer ticker.Stop()
	preparation := time.NewTicker(250 * time.Millisecond)
	defer preparation.Stop()
	return runtime.loop(ctx, ticker.C, preparation.C)
}

// loop 将计划时钟作为显式输入，生产周期固定十五秒而单元测试可重放完整计划窗口。
func (runtime *Runtime) loop(ctx context.Context, sampling, preparation <-chan time.Time) error {
	for {
		select {
		case <-ctx.Done():
			return nil
		case at := <-sampling:
			if ctx.Err() != nil {
				return nil
			}
			runtime.recordSchedule(at)
			if err := runtime.capture(ctx, at); err != nil {
				return err
			}
		case <-preparation:
			if err := runtime.prepare(); err != nil {
				return err
			}
		case acknowledged := <-runtime.acknowledgements:
			if err := runtime.commitReceipt(acknowledged); err != nil {
				return err
			}
		}
	}
}

// recordSchedule 用计划 tick 的单调间隔记录遗漏周期，慢采集不会静默改变十五秒画像。
func (runtime *Runtime) recordSchedule(at time.Time) {
	if !runtime.lastScheduled.IsZero() {
		periods := at.Sub(runtime.lastScheduled) / (15 * time.Second)
		if periods > 1 {
			missed := uint64(periods - 1)
			runtime.skippedPeriods += missed
			runtime.Logger.Warn("metric collection periods skipped", "count", missed, "total", runtime.skippedPeriods)
		}
	}
	runtime.lastScheduled = at
}

// prepare 在采集后台完成到期丢弃与磁盘读取，心跳线程只读取原子内存视图。
func (runtime *Runtime) prepare() error {
	now := time.Now()
	points, err := runtime.Spool.Pending(now)
	if err != nil {
		return err
	}
	summaries, err := runtime.Spool.Summaries(now)
	if err != nil {
		return err
	}
	runtime.view.Store(&Outbound{Points: points, Summaries: summaries, PreparedAt: now})
	return nil
}

// commitReceipt 在持久应用和新快照发布后才恢复发送，磁盘故障始终保留屏蔽状态。
func (runtime *Runtime) commitReceipt(acknowledged receipt) error {
	if err := runtime.persistReceipt(acknowledged); err != nil {
		return err
	}
	if err := runtime.prepare(); err != nil {
		return err
	}
	runtime.queuedReceipts.Add(-1)
	return nil
}

// persistReceipt 只删除已关联的终态点，RETRY 和未出现在回执中的点仍由持久队列负责。
func (runtime *Runtime) persistReceipt(acknowledged receipt) error {
	if acknowledged.summary != nil {
		return runtime.Spool.AcknowledgeSummary(acknowledged.summary.SpoolGeneration, acknowledged.summary.LossSeq)
	}
	for _, point := range acknowledged.metric.Points {
		if err := runtime.Spool.Acknowledge(point.SampleID, point.Status); err != nil {
			return err
		}
	}
	return nil
}

// capture 保存有效点和明确不可用观测，超过二百实际系列拒绝整轮扩张。
func (runtime *Runtime) capture(ctx context.Context, at time.Time) error {
	collected := runtime.Collector.Collect(ctx)
	if ctx.Err() != nil {
		return nil
	}
	for source, reason := range collected.Unavailable {
		runtime.Logger.Warn("metric collector unavailable", "source", source, "code", reason)
	}
	points := make([]Point, 0, len(collected.Observations))
	series := make(map[string]bool)
	for _, observation := range collected.Observations {
		point, err := Bind(observation, map[string]string{"host_id": runtime.HostID, "agent_id": runtime.AgentID}, at.UnixMilli())
		if err != nil {
			return err
		}
		age := time.Since(at).Milliseconds()
		if age > 0 {
			point.SampleAgeMs = age
		}
		series[point.Metric+"/"+observation.Alias] = true
		points = append(points, point)
	}
	if len(series) > 200 {
		return errors.New("METRIC_SERIES_LIMIT")
	}
	return runtime.Spool.Enqueue(points, time.Now())
}

// Batch 是仅含冻结样本字段的批量负载，不把主机身份作为可自报标签上传。
type Batch struct {
	Samples []Point `json:"samples"`
}

// PointAck 承载服务端明确逐点结果，不等同于 transport 心跳确认。
type PointAck struct {
	SampleID string `json:"sampleId"`
	Status   string `json:"status"`
	Reason   string `json:"reason"`
}

// Ack 对批次中的每点分别确认，缺失回执点继续保留。
type Ack struct {
	Points []PointAck `json:"points"`
}

// SummaryAck 只确认持久丢弃摘要接收，不能移除指标值。
type SummaryAck struct {
	SpoolGeneration string `json:"spoolGeneration"`
	LossSeq         uint64 `json:"lossSeq"`
}
