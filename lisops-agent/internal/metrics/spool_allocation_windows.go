package metrics

import (
	"errors"
	"golang.org/x/sys/windows"
	"unsafe"
)

var getDiskFreeSpace = windows.NewLazySystemDLL("kernel32.dll").NewProc("GetDiskFreeSpaceW")

// fileStandardInformation 对应 FILE_STANDARD_INFO，只使用操作系统 allocation 结果。
type fileStandardInformation struct {
	AllocationSize, EndOfFile int64
	NumberOfLinks             uint32
	DeletePending, Directory  uint8
}

// filesystemAllocationUnit 查询当前卷真实簇大小，不把未知或超预算分配单元假定为零。
func filesystemAllocationUnit(path string) (int, error) {
	encoded, err := windows.UTF16PtrFromString(path)
	if err != nil {
		return 0, err
	}
	var root [windows.MAX_PATH]uint16
	if err := windows.GetVolumePathName(encoded, &root[0], uint32(len(root))); err != nil {
		return 0, err
	}
	var sectors, bytesPerSector, free, total uint32
	ok, _, _ := getDiskFreeSpace.Call(uintptr(unsafe.Pointer(&root[0])), uintptr(unsafe.Pointer(&sectors)), uintptr(unsafe.Pointer(&bytesPerSector)), uintptr(unsafe.Pointer(&free)), uintptr(unsafe.Pointer(&total)))
	if ok == 0 {
		return 0, errors.New("SPOOL_ALLOCATION_UNAVAILABLE")
	}
	unit := uint64(sectors) * uint64(bytesPerSector)
	if unit < 4096 {
		unit = 4096
	}
	if unit > 65536 {
		return 0, errors.New("SPOOL_FILESYSTEM_UNSUPPORTED")
	}
	return int(unit), nil
}

// fileAllocatedBytes 通过稳定只读句柄查询 allocation，拒绝重解析对象。
func fileAllocatedBytes(path string) (int64, error) {
	encoded, err := windows.UTF16PtrFromString(path)
	if err != nil {
		return 0, err
	}
	handle, err := windows.CreateFile(encoded, windows.FILE_READ_ATTRIBUTES, windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE|windows.FILE_SHARE_DELETE, nil, windows.OPEN_EXISTING, windows.FILE_FLAG_BACKUP_SEMANTICS|windows.FILE_FLAG_OPEN_REPARSE_POINT, 0)
	if err != nil {
		return 0, err
	}
	defer windows.CloseHandle(handle)
	var identity windows.ByHandleFileInformation
	if windows.GetFileInformationByHandle(handle, &identity) != nil || identity.FileAttributes&windows.FILE_ATTRIBUTE_REPARSE_POINT != 0 {
		return 0, errors.New("SPOOL_FILE_UNSAFE")
	}
	var standard fileStandardInformation
	if err := windows.GetFileInformationByHandleEx(handle, windows.FileStandardInfo, (*byte)(unsafe.Pointer(&standard)), uint32(unsafe.Sizeof(standard))); err != nil {
		return 0, err
	}
	return standard.AllocationSize, nil
}
