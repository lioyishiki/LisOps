package evidence

import (
	"context"
	"errors"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/hostsource"
	"github.com/shirou/gopsutil/v4/host"
	gp "github.com/shirou/gopsutil/v4/process"
	"github.com/tklauser/go-sysconf"
)

// processClock 保存库读取的启动时间和内核时钟频率，启动标识不经过毫秒舍入。
type processClock struct {
	boot  time.Time
	ticks float64
}

// linuxProcessClock 用成熟系统接口取得时钟，失败时不接受库内默认频率作为真实采样依据。
func linuxProcessClock(ctx context.Context) (processClock, error) {
	ticks, err := sysconf.Sysconf(sysconf.SC_CLK_TCK)
	if err != nil || ticks <= 0 {
		return processClock{}, errors.New("PROCESS_CLOCK_UNAVAILABLE")
	}
	boot, err := host.BootTimeWithContext(ctx)
	if err != nil || boot == 0 {
		return processClock{}, errors.New("PROCESS_BOOT_UNAVAILABLE")
	}
	return processClock{boot: time.Unix(int64(boot), 0), ticks: float64(ticks)}, nil
}

// readProcesses 由库枚举进程，最多保留 65536 项，名称和精确启动身份使用安全薄适配。
func readProcesses(ctx context.Context) (map[int]processCounter, bool, error) {
	ctx = hostsource.Context(ctx)
	clock, err := linuxProcessClock(ctx)
	if err != nil {
		return nil, false, err
	}
	pids, err := gp.PidsWithContext(ctx)
	if err != nil {
		return nil, false, err
	}
	counters := make(map[int]processCounter)
	for _, pid := range pids {
		if ctx.Err() != nil {
			return nil, false, ctx.Err()
		}
		if pid <= 0 {
			continue
		}
		if len(counters) >= 65536 {
			return counters, true, nil
		}
		counter, err := linuxProcess(ctx, int(pid), clock)
		if err != nil {
			counter = unavailableProcess(Process{PID: int(pid)}, err)
		}
		counters[int(pid)] = counter
	}
	return counters, false, nil
}

// linuxProcess 不调用库的 Name/Status，它们可能为长名称隐式读取 cmdline。
func linuxProcess(ctx context.Context, pid int, clock processClock) (processCounter, error) {
	counter, err := linuxProcessIdentity(pid, clock)
	if err != nil {
		return processCounter{}, err
	}
	probe := &gp.Process{Pid: int32(pid)}
	parent, err := probe.PpidWithContext(ctx)
	if err != nil {
		return processCounter{}, err
	}
	counter.process.PPID = int(parent)
	counter = processStatistics(ctx, probe, counter)
	if !counter.readable {
		return counter, nil
	}
	verified, err := linuxProcessIdentity(pid, clock)
	if err != nil {
		return unavailableProcess(counter.process, err), nil
	}
	if verified.identity != counter.identity {
		return unavailableProcess(counter.process, gp.ErrorProcessNotRunning), nil
	}
	return counter, nil
}

// linuxProcessIdentity 只从 stat 读取短名称、状态和未舍入启动标识，避免毫秒舍入弱化 PID 复用检测。
func linuxProcessIdentity(pid int, clock processClock) (processCounter, error) {
	encoded, err := os.ReadFile("/proc/" + strconv.Itoa(pid) + "/stat")
	if err != nil {
		return processCounter{}, err
	}
	return parseLinuxProcessIdentity(string(encoded), clock)
}

// parseLinuxProcessIdentity 仅保留库无法在安全字段约束下提供的元数据，不再解析 CPU/RSS。
func parseLinuxProcessIdentity(encoded string, clock processClock) (processCounter, error) {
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
	startedTicks, err := strconv.ParseUint(fields[19], 10, 64)
	if err != nil {
		return processCounter{}, err
	}
	started := clock.boot.Add(time.Duration(float64(startedTicks) / clock.ticks * float64(time.Second))).UTC().Format(time.RFC3339Nano)
	return processCounter{process: Process{PID: pid, Name: boundedName(encoded[open+1 : close]), Status: fields[0], StartedAt: &started}, identity: strconv.FormatUint(startedTicks, 10)}, nil
}
