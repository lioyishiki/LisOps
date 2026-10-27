package evidence

import (
	"context"
	"strconv"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

var processMemory = windows.NewLazySystemDLL("psapi.dll").NewProc("GetProcessMemoryInfo")

// processMemoryCounters 对应只读 PROCESS_MEMORY_COUNTERS，仅读取工作集大小。
type processMemoryCounters struct {
	Size, PageFaultCount                                                                                                                                                   uint32
	PeakWorkingSetSize, WorkingSetSize, QuotaPeakPagedPoolUsage, QuotaPagedPoolUsage, QuotaPeakNonPagedPoolUsage, QuotaNonPagedPoolUsage, PagefileUsage, PeakPagefileUsage uintptr
}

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
			counters[pid] = windowsProcess(entry)
		}
		err = windows.Process32Next(snapshot, &entry)
	}
	if err != windows.ERROR_NO_MORE_FILES {
		return nil, false, err
	}
	return counters, false, nil
}

// windowsProcess 不请求提权，权限不足保留明确不可用字段与 null CPU/RSS。
func windowsProcess(entry windows.ProcessEntry32) processCounter {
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
	counter.cpuSeconds = float64(uint64(kernel.HighDateTime)<<32|uint64(kernel.LowDateTime))/1e7 + float64(uint64(user.HighDateTime)<<32|uint64(user.LowDateTime))/1e7
	counter.readable = true
	memory := processMemoryCounters{}
	memory.Size = uint32(unsafe.Sizeof(memory))
	ok, _, _ := processMemory.Call(uintptr(handle), uintptr(unsafe.Pointer(&memory)), uintptr(memory.Size))
	if ok != 0 {
		rss := uint64(memory.WorkingSetSize)
		counter.process.RSSBytes = &rss
	}
	return counter
}
