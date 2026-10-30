package evidence

import (
	"errors"
	"os"
	"path/filepath"
	"strings"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"golang.org/x/sys/unix"
)

// openLogSource 逐层通过不跟随链接的目录句柄定位固定文件，并拒绝硬链接和打开竞态。
func openLogSource(source config.LogSource) (*os.File, func(), error) {
	if !filepath.IsAbs(source.Directory) || filepath.Base(source.File) != source.File || strings.ContainsAny(source.File, "/\\:\x00") || source.File == "." || source.File == ".." {
		return nil, nil, errors.New("LOG_PATH_REJECTED")
	}
	directory, err := unix.Open("/", unix.O_RDONLY|unix.O_DIRECTORY|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, nil, err
	}
	for _, component := range strings.Split(strings.TrimPrefix(filepath.Clean(source.Directory), "/"), "/") {
		next, openErr := unix.Openat(directory, component, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
		unix.Close(directory)
		if openErr != nil {
			return nil, nil, openErr
		}
		directory = next
	}
	defer unix.Close(directory)
	descriptor, err := unix.Openat(directory, source.File, unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, nil, err
	}
	file := os.NewFile(uintptr(descriptor), source.File)
	var opened, current unix.Stat_t
	if unix.Fstat(descriptor, &opened) != nil || unix.Fstatat(directory, source.File, &current, unix.AT_SYMLINK_NOFOLLOW) != nil || opened.Mode&unix.S_IFMT != unix.S_IFREG || opened.Nlink != 1 || opened.Dev != current.Dev || opened.Ino != current.Ino {
		file.Close()
		return nil, nil, errors.New("LOG_FILE_UNSAFE")
	}
	return file, func() { file.Close() }, nil
}

// verifyLogSource 在外发前重检同一文件句柄，读取中新增硬链接也必须拒绝。
func verifyLogSource(file *os.File) error {
	var metadata unix.Stat_t
	if unix.Fstat(int(file.Fd()), &metadata) != nil || metadata.Nlink != 1 || metadata.Mode&unix.S_IFMT != unix.S_IFREG {
		return errors.New("LOG_FILE_CHANGED")
	}
	return nil
}
