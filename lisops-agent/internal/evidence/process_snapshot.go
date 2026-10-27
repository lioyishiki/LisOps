package evidence

import (
	"context"
	"math"
	"runtime"
	"sort"
	"time"
	"unicode/utf8"
)

// Process 只包含七个批准的只读字段，缺失 CPU 或 RSS 使用 null。
type Process struct {
	PID        int      `json:"pid"`
	PPID       int      `json:"ppid"`
	Name       string   `json:"name"`
	CPUPercent *float64 `json:"cpuPercent"`
	RSSBytes   *uint64  `json:"rssBytes"`
	Status     string   `json:"status"`
	StartedAt  *string  `json:"startedAt"`
}

// processCounter 在本地保留 CPU 累计量与开始身份，永不读取 cmdline、env、cwd 或 exe。
type processCounter struct {
	process    Process
	cpuSeconds float64
	identity   string
	readable   bool
}

// ProcessSnapshot 保存整批共享双采样窗口与归一化方法，不逐进程串行等待。
type ProcessSnapshot struct {
	Processes        []Process `json:"processes"`
	SampleStart      string    `json:"sampleStart"`
	SampleEnd        string    `json:"sampleEnd"`
	SampleWindowMs   int64     `json:"sampleWindowMs"`
	CPUNormalization string    `json:"cpuNormalization"`
	LogicalCores     int       `json:"logicalCores"`
}

// processResponse 使用同一单调间隔计算所有进程，首样本和 PID 复用明确不足。
func processResponse(ctx context.Context, request Request) Response {
	window := 500
	if request.Parameters.SampleWindowMs != nil {
		window = *request.Parameters.SampleWindowMs
	}
	start := time.Now()
	first, firstTruncated, err := readProcesses(ctx)
	if err != nil {
		return rejection(request, "UNAVAILABLE", "PROCESS_SOURCE_UNAVAILABLE")
	}
	timer := time.NewTimer(time.Duration(window) * time.Millisecond)
	defer timer.Stop()
	select {
	case <-timer.C:
	case <-ctx.Done():
		return rejection(request, "REJECTED", "EVIDENCE_DEADLINE_EXCEEDED")
	}
	second, secondTruncated, err := readProcesses(ctx)
	end := time.Now()
	if err != nil {
		return rejection(request, "UNAVAILABLE", "PROCESS_SOURCE_UNAVAILABLE")
	}
	snapshot, truncated, insufficient := normalizeProcesses(first, second, request.Parameters.Limit, end.Sub(start))
	snapshot.SampleStart = start.UTC().Format(time.RFC3339Nano)
	snapshot.SampleEnd = end.UTC().Format(time.RFC3339Nano)
	response := Response{EvidenceType: request.EvidenceType, HostID: request.HostID, Status: "AVAILABLE", Reason: "OK", CollectedAt: end.UTC().Format(time.RFC3339Nano), Source: "os-process", Truncated: truncated || firstTruncated || secondTruncated, Quality: []string{}, Content: snapshot}
	if insufficient {
		response.Quality = append(response.Quality, "INSUFFICIENT_SAMPLE")
	}
	response.Quality = append(response.Quality, processMetadataQuality(snapshot.Processes)...)
	return response
}

// processMetadataQuality 在顶层说明受限元数据缺失，避免把 null RSS 或启动时间伪装成完整结果。
func processMetadataQuality(processes []Process) []string {
	permission, missing := false, false
	for _, process := range processes {
		permission = permission || process.Status == "PERMISSION_DENIED"
		missing = missing || process.RSSBytes == nil || process.StartedAt == nil
	}
	quality := []string{}
	if permission {
		quality = append(quality, "PERMISSION_DENIED")
	}
	if missing {
		quality = append(quality, "METADATA_UNAVAILABLE")
	}
	return quality
}

// normalizeProcesses 合并新建与退出身份，未知 CPU 置尾，已知 CPU 降序后按 PID 稳定排序。
func normalizeProcesses(first, second map[int]processCounter, limit int, interval time.Duration) (ProcessSnapshot, bool, bool) {
	processes := make([]Process, 0, len(first)+len(second))
	insufficient := false
	cores := runtime.NumCPU()
	for pid, current := range second {
		previous, exists := first[pid]
		current.process.Name = boundedName(current.process.Name)
		if exists && previous.identity == current.identity && previous.readable && current.readable {
			current.process.CPUPercent = ProcessCPU(previous.cpuSeconds, current.cpuSeconds, interval, cores)
		}
		if current.process.CPUPercent == nil {
			insufficient = true
		}
		processes = append(processes, current.process)
	}
	for pid, previous := range first {
		if _, exists := second[pid]; !exists {
			previous.process.CPUPercent = nil
			previous.process.Status = "EXITED_DURING_SAMPLE"
			processes = append(processes, previous.process)
			insufficient = true
		}
	}
	sort.Slice(processes, func(i, j int) bool {
		left, right := processes[i], processes[j]
		if left.CPUPercent == nil && right.CPUPercent != nil {
			return false
		}
		if left.CPUPercent != nil && right.CPUPercent == nil {
			return true
		}
		if left.CPUPercent != nil && right.CPUPercent != nil && *left.CPUPercent != *right.CPUPercent {
			return *left.CPUPercent > *right.CPUPercent
		}
		return left.PID < right.PID
	})
	truncated := len(processes) > limit
	if truncated {
		processes = processes[:limit]
	}
	return ProcessSnapshot{Processes: processes, SampleWindowMs: interval.Milliseconds(), CPUNormalization: "MACHINE_CAPACITY_PERCENT", LogicalCores: cores}, truncated, insufficient
}

// ProcessCPU 计算整机容量百分比，真实零增量才返回零，回退和无效间隔返回 null。
func ProcessCPU(previous, current float64, interval time.Duration, cores int) *float64 {
	if current < previous || previous < 0 || interval <= 0 || cores <= 0 {
		return nil
	}
	percent := 100 * (current - previous) / interval.Seconds() / float64(cores)
	if math.IsNaN(percent) || math.IsInf(percent, 0) || percent < 0 || percent > 100 {
		return nil
	}
	return &percent
}

// boundedName 按 UTF-8 字节限制名称，丢弃控制字符和完整路径。
func boundedName(name string) string {
	cleaned := make([]rune, 0, len(name))
	for _, character := range name {
		if character >= 32 && character != 127 && character != '/' && character != '\\' {
			cleaned = append(cleaned, character)
		}
	}
	name = string(cleaned)
	for len(name) > 128 {
		_, size := utf8.DecodeLastRuneInString(name)
		name = name[:len(name)-size]
	}
	return name
}
