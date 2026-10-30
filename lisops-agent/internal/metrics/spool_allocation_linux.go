package metrics

import (
	"errors"
	"golang.org/x/sys/unix"
)

// filesystemAllocationUnit 读取 Linux 实际分配单元，拒绝未纳入预算的异常文件系统。
func filesystemAllocationUnit(path string) (int, error) {
	var capacity unix.Statfs_t
	if err := unix.Statfs(path, &capacity); err != nil {
		return 0, err
	}
	unit := int(capacity.Bsize)
	if unit < 4096 {
		unit = 4096
	}
	if unit > 65536 {
		return 0, errors.New("SPOOL_FILESYSTEM_UNSUPPORTED")
	}
	return unit, nil
}

// fileAllocatedBytes 使用 st_blocks 核算实际分配，区别稀疏文件逻辑长度。
func fileAllocatedBytes(path string) (int64, error) {
	var metadata unix.Stat_t
	if err := unix.Lstat(path, &metadata); err != nil {
		return 0, err
	}
	return metadata.Blocks * 512, nil
}
