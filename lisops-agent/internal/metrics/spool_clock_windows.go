package metrics

import (
	"encoding/hex"
	"errors"
	"unsafe"

	"golang.org/x/sys/windows"
)

var getTickCount64 = windows.NewLazySystemDLL("kernel32.dll").NewProc("GetTickCount64")

// bootEnvironment 对应 SYSTEM_BOOT_ENVIRONMENT_INFORMATION，只读取本次系统启动 GUID。
type bootEnvironment struct {
	BootIdentifier [16]byte
	FirmwareType   uint32
	Reserved       uint32
	BootFlags      uint64
}

// readAgeClock 使用内核启动 GUID 与 GetTickCount64，避免墙上时钟回拨影响持久 TTL。
func readAgeClock() (ageStamp, error) {
	var environment bootEnvironment
	var returned uint32
	if windows.NtQuerySystemInformation(windows.SystemBootEnvironmentInformation, unsafe.Pointer(&environment), uint32(unsafe.Sizeof(environment)), &returned) != nil || environment.BootIdentifier == [16]byte{} {
		return ageStamp{}, errors.New("SPOOL_CLOCK_UNAVAILABLE")
	}
	ticks, _, _ := getTickCount64.Call()
	return ageStamp{BootID: hex.EncodeToString(environment.BootIdentifier[:]), UptimeMs: int64(ticks)}, nil
}
