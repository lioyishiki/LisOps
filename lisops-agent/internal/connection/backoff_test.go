package connection

import (
	"context"
	"testing"
	"time"
)

// TestBackoffGrowthBoundsAndReset 验证指数退避的增长、上下界及成功后重置行为。
func TestBackoffGrowthBoundsAndReset(t *testing.T) {
	backoff := &Backoff{random: func() float64 { return 0.5 }}
	expected := []time.Duration{1, 2, 4, 8, 16, 32, 60}
	for _, seconds := range expected {
		if delay := backoff.Next(); delay != seconds*time.Second {
			t.Fatalf("delay %s, expected%ds", delay, seconds)
		}
	}
	for range 20 {
		if delay := backoff.Next(); delay < time.Second || delay > 60*time.Second {
			t.Fatal("out of bounds", delay)
		}
	}
	backoff.Reset()
	if backoff.Next() != time.Second {
		t.Fatal("reset did not restart")
	}
}

// TestCanceledBackoffReturnsImmediately 验证取消可立即中断最长退避，避免关闭时等待完整重试间隔。
func TestCanceledBackoffReturnsImmediately(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	started := time.Now()
	if err := wait(ctx, 60*time.Second); err == nil || time.Since(started) > time.Second {
		t.Fatal("cancellation did not interrupt backoff")
	}
}
