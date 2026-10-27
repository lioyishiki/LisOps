package metrics

import "time"

// ageStamp 使用操作系统启动身份与包含休眠的 uptime，持久化后也不依赖可回拨的墙上时钟。
type ageStamp struct {
	BootID   string `json:"bootId"`
	UptimeMs int64  `json:"uptimeMs"`
}

// elapsedAge 只在同一次系统启动且累计时钟前进时证明年龄；无法证明时要求保守淘汰。
func elapsedAge(previous, current ageStamp) (time.Duration, bool) {
	if previous.BootID == "" || previous.BootID != current.BootID || previous.UptimeMs < 0 || current.UptimeMs < previous.UptimeMs {
		return 0, false
	}
	return time.Duration(current.UptimeMs-previous.UptimeMs) * time.Millisecond, true
}
