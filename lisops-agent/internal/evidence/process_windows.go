package evidence

import (
	"context"
	"strconv"
	"time"
	"unsafe"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/hostsource"
	gp "github.com/shirou/gopsutil/v4/process"
	"golang.org/x/sys/windows"
)

// readProcesses 使用 Toolhelp 与受限查询句柄，名称只来自短可执行名。
func readProcesses(ctx context.Context) (map[int]processCounter, bool, error) {
	snapshot, err := windows.CreateToolhelp32Snapshot(windows.TH32CS_SNAPPROCESS, 0)
	if err != nil {
		return nil, false, err
	}
	defer windows.CloseHandle(snapshot)
	entry := windows.ProcessEntry32{Size: uint32(unsafe.Sizeof(windows.ProcessEntry32{}))}
	counters := make(map[int]processCounter)
	err = windows.Process32First(snapshot, &entry)
	for err == nil {
		if ctx.Err() != nil {
			return nil, false, ctx.Err()
		}
		if len(counters) >= 65536 {
			return counters, true, nil
		}
		pid := int(entry.ProcessID)
		if pid > 0 {
			counters[pid] = windowsProcess(hostsource.Context(ctx), entry)
		}
		err = windows.Process32Next(snapshot, &entry)
	}
	if err != windows.ERROR_NO_MORE_FILES {
		return nil, false, err
	}
	return counters, false, nil
}

// windowsProcess 不请求提权，权限不足保留明确不可用字段与 null CPU/RSS。
func windowsProcess(ctx context.Context, entry windows.ProcessEntry32) processCounter {
	counter := processCounter{process: Process{PID: int(entry.ProcessID), PPID: int(entry.ParentProcessID), Name: boundedName(windows.UTF16ToString(entry.ExeFile[:])), Status: "UNAVAILABLE"}, identity: "unavailable"}
	handle, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION|windows.PROCESS_VM_READ, false, entry.ProcessID)
	if err != nil {
		if err == windows.ERROR_ACCESS_DENIED {
			counter.process.Status = "PERMISSION_DENIED"
		}
		return counter
	}
	defer windows.CloseHandle(handle)
	var created, exited, kernel, user windows.Filetime
	if windows.GetProcessTimes(handle, &created, &exited, &kernel, &user) != nil {
		return counter
	}
	stamp := created.Nanoseconds()
	started := time.Unix(0, stamp).UTC().Format(time.RFC3339Nano)
	counter.process.StartedAt = &started
	counter.process.Status = "RUNNING"
	counter.identity = strconv.FormatInt(stamp, 10)
	// 保持原生 FILETIME 身份与短名称；库的 Name 会读取完整 exe 路径，不能使用。
	return processStatistics(ctx, &gp.Process{Pid: int32(entry.ProcessID)}, counter)
}
