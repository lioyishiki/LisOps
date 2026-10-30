package evidence

import (
	"errors"
	"os"
	"path/filepath"
	"strings"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"golang.org/x/sys/windows"
)

// openLogSource 保持所有父目录句柄禁止重命名，并通过句柄检查重解析点与硬链接。
func openLogSource(source config.LogSource) (*os.File, func(), error) {
	if !filepath.IsAbs(source.Directory) || filepath.Base(source.File) != source.File || strings.ContainsAny(source.File, "/\\:\x00") || source.File == "." || source.File == ".." {
		return nil, nil, errors.New("LOG_PATH_REJECTED")
	}
	directory := filepath.Clean(source.Directory)
	volume := filepath.VolumeName(directory)
	if volume == "" || strings.HasPrefix(volume, `\\`) {
		return nil, nil, errors.New("LOG_DIRECTORY_REJECTED")
	}
	parents := []windows.Handle{}
	cleanup := func() {
		for _, handle := range parents {
			windows.CloseHandle(handle)
		}
	}
	current := volume + `\`
	for _, component := range strings.Split(strings.TrimPrefix(directory, current), `\`) {
		if component == "" {
			continue
		}
		current = filepath.Join(current, component)
		handle, err := openSafeWindowsPath(current, windows.FILE_FLAG_BACKUP_SEMANTICS)
		if err != nil {
			cleanup()
			return nil, nil, err
		}
		parents = append(parents, handle)
	}
	handle, err := openSafeWindowsPath(filepath.Join(directory, source.File), 0)
	if err != nil {
		cleanup()
		return nil, nil, err
	}
	var metadata windows.ByHandleFileInformation
	if windows.GetFileInformationByHandle(handle, &metadata) != nil || metadata.NumberOfLinks != 1 || metadata.FileAttributes&windows.FILE_ATTRIBUTE_DIRECTORY != 0 {
		windows.CloseHandle(handle)
		cleanup()
		return nil, nil, errors.New("LOG_FILE_UNSAFE")
	}
	file := os.NewFile(uintptr(handle), source.File)
	return file, func() { file.Close(); cleanup() }, nil
}

// openSafeWindowsPath 使用 OPEN_REPARSE_POINT 检查原始对象，不跟随链接或请求提权。
func openSafeWindowsPath(path string, flags uint32) (windows.Handle, error) {
	encoded, err := windows.UTF16PtrFromString(path)
	if err != nil {
		return windows.InvalidHandle, err
	}
	handle, err := windows.CreateFile(encoded, windows.GENERIC_READ, windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE, nil, windows.OPEN_EXISTING, flags|windows.FILE_FLAG_OPEN_REPARSE_POINT, 0)
	if err != nil {
		return windows.InvalidHandle, err
	}
	var metadata windows.ByHandleFileInformation
	if windows.GetFileInformationByHandle(handle, &metadata) != nil || metadata.FileAttributes&windows.FILE_ATTRIBUTE_REPARSE_POINT != 0 {
		windows.CloseHandle(handle)
		return windows.InvalidHandle, errors.New("LOG_REPARSE_POINT_REJECTED")
	}
	return handle, nil
}

// verifyLogSource 在外发前复查原句柄链接数与重解析属性，禁止读取中改变安全边界。
func verifyLogSource(file *os.File) error {
	var metadata windows.ByHandleFileInformation
	if windows.GetFileInformationByHandle(windows.Handle(file.Fd()), &metadata) != nil || metadata.NumberOfLinks != 1 || metadata.FileAttributes&(windows.FILE_ATTRIBUTE_REPARSE_POINT|windows.FILE_ATTRIBUTE_DIRECTORY) != 0 {
		return errors.New("LOG_FILE_CHANGED")
	}
	return nil
}
