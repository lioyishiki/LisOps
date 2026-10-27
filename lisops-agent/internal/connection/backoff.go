package connection

import (
	"context"
	"math/rand/v2"
	"time"
)

// Backoff 保存单个连接重试序列的指数退避和随机抖动状态。
//
// 每个连接循环应持有独立实例，不支持多个协程同时调用 Reset 或 Next。
type Backoff struct {
	base   time.Duration
	random func() float64
}

// NewBackoff 创建带随机抖动的重连退避状态，避免大量探针同时重试。
func NewBackoff() *Backoff { return &Backoff{random: rand.Float64} }

// Reset 在连接完成 READY 鉴权后重置退避，使下次失败从最短间隔开始。
func (backoff *Backoff) Reset() { backoff.base = 0 }

// Next 按指数增长计算重试间隔并加入抖动，最终限制在一至六十秒。
//
// 每次调用都会推进退避状态；返回值包含抖动，调用方不应将其视为精确倍增序列。
func (backoff *Backoff) Next() time.Duration {
	if backoff.base == 0 {
		backoff.base = time.Second
	} else if backoff.base < 60*time.Second {
		backoff.base *= 2
	}
	if backoff.base > 60*time.Second {
		backoff.base = 60 * time.Second
	}
	delay := time.Duration(float64(backoff.base) * (0.8 + backoff.random()*0.4))
	return min(60*time.Second, max(time.Second, delay))
}

// wait 等待重连间隔，同时响应取消信号并释放定时器。
func wait(ctx context.Context, delay time.Duration) error {
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}
