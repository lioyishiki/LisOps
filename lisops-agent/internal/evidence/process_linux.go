package evidence

import (
	"context"
	"encoding/binary"
	"errors"
	"os"
	"strconv"
	"strings"
	"time"
)

// readProcesses 只访问 /proc/PID/stat，枚举上限阻止异常进程数占用无限内存。
func readProcesses(ctx context.Context) (map[int]processCounter, bool, error) {
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return nil, false, err
	}
	ticks, boot, err := linuxClock()
	if err != nil {
		return nil, false, err
	}
	counters := make(map[int]processCounter)
	truncated := false
	for _, entry := range entries {
		if ctx.Err() != nil {
			return nil, false, ctx.Err()
		}
		if !entry.IsDir() {
			continue
		}
		pid, err := strconv.Atoi(entry.Name())
		if err != nil || pid <= 0 {
			continue
		}
		if len(counters) >= 65536 {
			truncated = true
			break
		}
		counter, err := linuxProcess(pid, ticks, boot)
		if err != nil {
			status := "UNAVAILABLE"
			if errors.Is(err, os.ErrPermission) {
				status = "PERMISSION_DENIED"
			} else if errors.Is(err, os.ErrNotExist) {
				status = "EXITED_DURING_SAMPLE"
			}
			counters[pid] = processCounter{process: Process{PID: pid, Name: "", Status: status}, identity: "unavailable", readable: false}
			continue
		}
		counters[pid] = counter
	}
	return counters, truncated, nil
}

// linuxClock 从只读内核接口获取 USER_HZ 与启动时间，不执行 getconf 或其他命令。
func linuxClock() (float64, time.Time, error) {
	auxiliary, err := os.ReadFile("/proc/self/auxv")
	if err != nil {
		return 0, time.Time{}, err
	}
	ticks := uint64(0)
	for offset := 0; offset+16 <= len(auxiliary); offset += 16 {
		if binary.LittleEndian.Uint64(auxiliary[offset:offset+8]) == 17 {
			ticks = binary.LittleEndian.Uint64(auxiliary[offset+8 : offset+16])
			break
		}
	}
	if ticks == 0 {
		return 0, time.Time{}, errors.New("PROCESS_CLOCK_UNAVAILABLE")
	}
	encoded, err := os.ReadFile("/proc/stat")
	if err != nil {
		return 0, time.Time{}, err
	}
	for _, line := range strings.Split(string(encoded), "\n") {
		fields := strings.Fields(line)
		if len(fields) == 2 && fields[0] == "btime" {
			seconds, err := strconv.ParseInt(fields[1], 10, 64)
			if err != nil {
				return 0, time.Time{}, err
			}
			return float64(ticks), time.Unix(seconds, 0), nil
		}
	}
	return 0, time.Time{}, errors.New("PROCESS_BOOT_UNAVAILABLE")
}

// linuxProcess 使用括号终点正确解析含空格名称，进程 CPU 只来自累计 utime/stime。
func linuxProcess(pid int, ticks float64, boot time.Time) (processCounter, error) {
	path := "/proc/" + strconv.Itoa(pid)
	encoded, err := os.ReadFile(path + "/stat")
	if err != nil {
		return processCounter{}, err
	}
	return parseLinuxProcess(string(encoded), ticks, boot)
}

// parseLinuxProcess 提取批准字段，既不读取也不保留命令行和可执行路径。
func parseLinuxProcess(encoded string, ticks float64, boot time.Time) (processCounter, error) {
	open, close := strings.IndexByte(encoded, '('), strings.LastIndexByte(encoded, ')')
	if open < 1 || close <= open {
		return processCounter{}, errors.New("PROCESS_STAT_INVALID")
	}
	pid, err := strconv.Atoi(strings.TrimSpace(encoded[:open]))
	if err != nil {
		return processCounter{}, err
	}
	fields := strings.Fields(encoded[close+1:])
	if len(fields) < 22 {
		return processCounter{}, errors.New("PROCESS_STAT_INVALID")
	}
	ppid, err := strconv.Atoi(fields[1])
	if err != nil {
		return processCounter{}, err
	}
	user, err := strconv.ParseUint(fields[11], 10, 64)
	if err != nil {
		return processCounter{}, err
	}
	kernel, err := strconv.ParseUint(fields[12], 10, 64)
	if err != nil {
		return processCounter{}, err
	}
	startedTicks, err := strconv.ParseUint(fields[19], 10, 64)
	if err != nil {
		return processCounter{}, err
	}
	rssPages, err := strconv.ParseInt(fields[21], 10, 64)
	if err != nil || rssPages < 0 {
		return processCounter{}, errors.New("PROCESS_RSS_INVALID")
	}
	started := boot.Add(time.Duration(float64(startedTicks) / ticks * float64(time.Second))).UTC().Format(time.RFC3339Nano)
	rss := uint64(rssPages) * uint64(os.Getpagesize())
	return processCounter{process: Process{PID: pid, PPID: ppid, Name: boundedName(encoded[open+1 : close]), RSSBytes: &rss, Status: fields[0], StartedAt: &started}, cpuSeconds: float64(user+kernel) / ticks, identity: strconv.FormatUint(startedTicks, 10), readable: true}, nil
}
