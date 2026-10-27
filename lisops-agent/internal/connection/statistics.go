package connection

import "sync/atomic"

// Statistics 通过原子计数支持连接协程更新和模拟器并发读取。
type Statistics struct {
	active       atomic.Int64
	dials        atomic.Uint64
	sent         atomic.Uint64
	acknowledged atomic.Uint64
	failures     atomic.Uint64
}

// Snapshot 保存可序列化的连接与心跳计数，供资源基线观测使用。
type Snapshot struct {
	ActiveConnections      int64  `json:"activeConnections"`
	DialAttempts           uint64 `json:"dialAttempts"`
	HeartbeatsSent         uint64 `json:"heartbeatsSent"`
	HeartbeatsAcknowledged uint64 `json:"heartbeatsAcknowledged"`
	ConnectionErrors       uint64 `json:"connectionErrors"`
}

// Snapshot 逐项读取原子计数，供模拟器观测连接、心跳和错误数量。
//
// 各字段分别保证原子读取，但整份快照不保证对应同一个时刻。
func (statistics *Statistics) Snapshot() Snapshot {
	return Snapshot{ActiveConnections: statistics.active.Load(), DialAttempts: statistics.dials.Load(), HeartbeatsSent: statistics.sent.Load(), HeartbeatsAcknowledged: statistics.acknowledged.Load(), ConnectionErrors: statistics.failures.Load()}
}
