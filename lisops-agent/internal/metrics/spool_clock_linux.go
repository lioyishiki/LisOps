package metrics

import (
	"errors"
	"os"
	"strings"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"golang.org/x/sys/unix"
)

// readAgeClock 将本次内核 boot_id 与 CLOCK_BOOTTIME 绑定，进程重启和 NTP 校时均不延长 TTL。
func readAgeClock() (ageStamp, error) {
	encoded, err := os.ReadFile("/proc/sys/kernel/random/boot_id")
	if err != nil {
		return ageStamp{}, errors.New("SPOOL_CLOCK_UNAVAILABLE")
	}
	bootID := strings.TrimSpace(string(encoded))
	if !protocol.ValidUUID(bootID) {
		return ageStamp{}, errors.New("SPOOL_CLOCK_UNAVAILABLE")
	}
	var uptime unix.Timespec
	if unix.ClockGettime(unix.CLOCK_BOOTTIME, &uptime) != nil {
		return ageStamp{}, errors.New("SPOOL_CLOCK_UNAVAILABLE")
	}
	return ageStamp{BootID: bootID, UptimeMs: uptime.Sec*1000 + uptime.Nsec/1000000}, nil
}
