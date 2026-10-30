package evidence

import (
	"context"
	"errors"
	"math"
	"os"

	gp "github.com/shirou/gopsutil/v4/process"
)

// processStatistics 仅读取累计 CPU 与 RSS，不调用含名称补全或敏感路径读取的综合 API。
func processStatistics(ctx context.Context, probe *gp.Process, counter processCounter) processCounter {
	times, err := probe.TimesWithContext(ctx)
	if err != nil {
		return unavailableProcess(counter.process, err)
	}
	seconds := times.User + times.System
	if seconds < 0 || math.IsNaN(seconds) || math.IsInf(seconds, 0) {
		return unavailableProcess(counter.process, errors.New("PROCESS_CPU_INVALID"))
	}
	counter.cpuSeconds, counter.readable = seconds, true
	memory, err := probe.MemoryInfoWithContext(ctx)
	if err == nil {
		rss := memory.RSS
		counter.process.RSSBytes = &rss
	} else if errors.Is(err, os.ErrPermission) {
		counter.process.Status = "PERMISSION_DENIED"
	}
	return counter
}

// unavailableProcess 将来源错误投影到批准状态，不把失败结果变成成功零值。
func unavailableProcess(metadata Process, err error) processCounter {
	metadata.Status = "UNAVAILABLE"
	if errors.Is(err, os.ErrPermission) {
		metadata.Status = "PERMISSION_DENIED"
	} else if errors.Is(err, os.ErrNotExist) || errors.Is(err, gp.ErrorProcessNotRunning) {
		metadata.Status = "EXITED_DURING_SAMPLE"
	}
	metadata.CPUPercent, metadata.RSSBytes = nil, nil
	return processCounter{process: metadata, identity: "unavailable"}
}
