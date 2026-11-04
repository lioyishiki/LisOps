package runner

import (
	"context"
	"time"
)

// Started 只在实际创建进程后回报 PID 和时间，不把接收请求当成执行确认。
type Started struct {
	PID int       `json:"pid"`
	At  time.Time `json:"at"`
}

// Outcome 包含真实进程退出证据，启动失败不伪造成功、取消或 PID。
type Outcome struct {
	Status               string    `json:"status"`
	ExitCode             *int      `json:"exitCode"`
	Started              *Started  `json:"started"`
	FinishedAt           time.Time `json:"finishedAt"`
	Reason               string    `json:"reason"`
	RequiresManualReview bool      `json:"requiresManualReview"`
	Output               Output    `json:"output"`
}

// Run 执行可信目录命令；started 必须持久化启动证据，失败立即终止整个进程组。
func Run(ctx context.Context, command Command, started func(Started) error) Outcome {
	return runCommand(ctx, command, started)
}

// failure 构造无进程启动的确定失败，输出摘要仍使用规范空文本哈希。
func failure(reason string) Outcome {
	capture := outputCapture{}
	return Outcome{Status: "FAILED", FinishedAt: time.Now().UTC(), Reason: reason, Output: capture.snapshot()}
}
