package identity

import (
	"errors"
	"os"
	"path/filepath"
	"syscall"
)

func protectFile(file *os.File) error { return file.Chmod(0600) }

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
