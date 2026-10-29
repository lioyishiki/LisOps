package securefile

import (
	"errors"
	"os"
	"path/filepath"
	"syscall"
)

// protectFile 把新建秘密文件权限限制为所有者读写。
func protectFile(file *os.File) error { return file.Chmod(0600) }

// validateProtection 只允许当前有效用户持有的普通文件，拒绝组或其他用户获得权限。
func validateProtection(file *os.File) error {
	metadata, err := file.Stat()
	if err != nil || !metadata.Mode().IsRegular() || metadata.Mode().Perm()&0177 != 0 {
		return errors.New("IDENTITY_PERMISSIONS_TOO_BROAD")
	}
	owner, valid := metadata.Sys().(*syscall.Stat_t)
	if !valid || owner.Uid != uint32(os.Geteuid()) {
		return errors.New("IDENTITY_OWNER_MISMATCH")
	}
	return nil
}

// replaceFile 原子重命名受保护文件后同步父目录，使替换结果落盘。
func replaceFile(source, target string) error {
	if err := os.Rename(source, target); err != nil {
		return errors.New("IDENTITY_REPLACE_FAILED")
	}
	directory, err := os.Open(filepath.Dir(target))
	if err != nil {
		return err
	}
	defer directory.Close()
	return directory.Sync()
}
