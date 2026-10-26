package connection

import "sync/atomic"

type Statistics struct {
	active       atomic.Int64
	dials        atomic.Uint64
	sent         atomic.Uint64
	acknowledged atomic.Uint64
	failures     atomic.Uint64
}

type Snapshot struct {
	ActiveConnections      int64  `json:"activeConnections"`
	DialAttempts           uint64 `json:"dialAttempts"`
	HeartbeatsSent         uint64 `json:"heartbeatsSent"`
	HeartbeatsAcknowledged uint64 `json:"heartbeatsAcknowledged"`
	ConnectionErrors       uint64 `json:"connectionErrors"`
}

func (statistics *Statistics) Snapshot() Snapshot {
	return Snapshot{ActiveConnections: statistics.active.Load(), DialAttempts: statistics.dials.Load(), HeartbeatsSent: statistics.sent.Load(), HeartbeatsAcknowledged: statistics.acknowledged.Load(), ConnectionErrors: statistics.failures.Load()}
}
