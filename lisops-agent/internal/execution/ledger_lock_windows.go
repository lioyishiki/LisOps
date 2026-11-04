package execution

import (
	"errors"
	"os"
	"path/filepath"

	"golang.org/x/sys/windows"
)

// validateLedgerDirectory 拒绝重解析目录，具体账项继续由 securefile 校验所有者 ACL。
func validateLedgerDirectory(directory string) error {
	stat, err := os.Lstat(directory)
	if err != nil || !stat.IsDir() || stat.Mode()&os.ModeSymlink != 0 {
		return errors.New("EXECUTION_LEDGER_DIRECTORY_UNSAFE")
	}
	return nil
}

// lockLedger 使用 Windows 非阻塞独占锁，测试与恢复同样不得并行打开一份账本。
func lockLedger(directory string) (*os.File, error) {
	file, err := os.OpenFile(filepath.Join(directory, "execution.lock"), os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return nil, errors.New("EXECUTION_LEDGER_LOCK_FAILED")
	}
	if err := windows.LockFileEx(windows.Handle(file.Fd()), windows.LOCKFILE_EXCLUSIVE_LOCK|windows.LOCKFILE_FAIL_IMMEDIATELY, 0, 1, 0, &windows.Overlapped{}); err != nil {
		file.Close()
		return nil, errors.New("EXECUTION_LEDGER_IN_USE")
	}
	return file, nil
}
