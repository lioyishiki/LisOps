package execution

import (
	"errors"
	"os"
	"path/filepath"
	"syscall"

	"golang.org/x/sys/unix"
)

// validateLedgerDirectory 限制账本目录为当前用户独占且非链接目录。
func validateLedgerDirectory(directory string) error {
	stat, err := os.Lstat(directory)
	if err != nil || !stat.IsDir() || stat.Mode().Perm()&0077 != 0 {
		return errors.New("EXECUTION_LEDGER_DIRECTORY_UNSAFE")
	}
	owner, valid := stat.Sys().(*syscall.Stat_t)
	if !valid || owner.Uid != uint32(os.Geteuid()) {
		return errors.New("EXECUTION_LEDGER_DIRECTORY_UNSAFE")
	}
	return nil
}

// lockLedger 使用操作系统进程锁，崩溃时自动释放，不靠可误删的 PID 文件互斥。
func lockLedger(directory string) (*os.File, error) {
	descriptor, err := unix.Open(filepath.Join(directory, "execution.lock"), unix.O_CREAT|unix.O_RDWR|unix.O_CLOEXEC|unix.O_NOFOLLOW, 0600)
	if err != nil {
		return nil, errors.New("EXECUTION_LEDGER_LOCK_FAILED")
	}
	file := os.NewFile(uintptr(descriptor), "execution.lock")
	if err := unix.Flock(descriptor, unix.LOCK_EX|unix.LOCK_NB); err != nil {
		file.Close()
		return nil, errors.New("EXECUTION_LEDGER_IN_USE")
	}
	return file, nil
}
