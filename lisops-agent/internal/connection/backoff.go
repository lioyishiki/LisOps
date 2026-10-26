package connection

import (
	"context"
	"math/rand/v2"
	"time"
)

type Backoff struct {
	base   time.Duration
	random func() float64
}

func NewBackoff() *Backoff { return &Backoff{random: rand.Float64} }

func (backoff *Backoff) Reset() { backoff.base = 0 }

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
