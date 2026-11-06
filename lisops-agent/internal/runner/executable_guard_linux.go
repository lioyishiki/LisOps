package runner

import (
	"errors"
	"os"
	"path/filepath"

	"golang.org/x/sys/unix"
)

// openExecutable 锁定普通 ELF 的文件描述符，随后从该 inode 启动以封闭检查/执行竞态。
func openExecutable(command Command) (*os.File, error) {
	if err := validateTrustedDirectories(command.Path); err != nil {
		return nil, err
	}
	descriptor, err := unix.Openat2(unix.AT_FDCWD, command.Path, &unix.OpenHow{Flags: unix.O_RDONLY | unix.O_CLOEXEC, Resolve: unix.RESOLVE_NO_SYMLINKS | unix.RESOLVE_NO_MAGICLINKS})
	if err != nil {
		return nil, errors.New("EXECUTABLE_UNTRUSTED")
	}
	file := os.NewFile(uintptr(descriptor), command.Path)
	if err := validateExecutable(file); err != nil {
		file.Close()
		return nil, err
	}
	return file, nil
}

// validateTrustedDirectories 不信任可由非 root 修改的路径组件，也不跟随目录软链接。
func validateTrustedDirectories(path string) error {
	for directory := filepath.Dir(path); ; directory = filepath.Dir(directory) {
		var stat unix.Stat_t
		if unix.Lstat(directory, &stat) != nil || stat.Mode&unix.S_IFMT != unix.S_IFDIR || stat.Uid != 0 || stat.Mode&0022 != 0 {
			return errors.New("EXECUTABLE_DIRECTORY_UNTRUSTED")
		}
		if directory == "/" {
			return nil
		}
	}
}

// validateExecutable 只接受可信 root 安装的非 set-id ELF；脚本解释器不进入执行目录。
func validateExecutable(file *os.File) error {
	var stat unix.Stat_t
	if unix.Fstat(int(file.Fd()), &stat) != nil || stat.Mode&unix.S_IFMT != unix.S_IFREG || stat.Uid != 0 || stat.Mode&0022 != 0 || stat.Mode&06000 != 0 || stat.Mode&0111 == 0 {
		return errors.New("EXECUTABLE_UNTRUSTED")
	}
	var header [4]byte
	if _, err := file.ReadAt(header[:], 0); err != nil || header != [4]byte{0x7f, 'E', 'L', 'F'} {
		return errors.New("EXECUTABLE_NOT_ELF")
	}
	return nil
}
