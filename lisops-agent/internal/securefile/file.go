// Package securefile 提供限长受保护读取、平台权限校验和原子文件替换。
package securefile

import (
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
)

// 保留既有临时文件命名与错误码，使升级后的队列仍能清理中断写入遗留文件。
const temporaryPrefix = ".lisops-identity-"

// Read 先校验已打开文件的类型、所有者与权限，再限长读取。
//
// maximum 指定字节上限；权限不合规、超限或读取失败时返回错误。
// 文件打开失败保留底层错误，调用方可用 errors.Is 判断 os.ErrNotExist。
// 函数始终关闭自己打开的文件，调用方只持有返回的字节。
func Read(path string, maximum int64) ([]byte, error) {
	file, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	if err := validateProtection(file); err != nil {
		return nil, err
	}
	encoded, err := io.ReadAll(io.LimitReader(file, maximum+1))
	if err != nil || int64(len(encoded)) > maximum {
		return nil, errors.New("PROTECTED_FILE_UNREADABLE")
	}
	return encoded, nil
}

// Replace 在目标目录准备受保护临时文件，刷盘后替换目标，避免部分写入破坏已有内容。
//
// path 的父目录须已存在，encoded 是要完整保存的字节。
// 函数负责清理临时文件；替换或同步失败返回错误，已完成的替换不会自动回滚。
func Replace(path string, encoded []byte) error {
	// 与目标位于同一目录，确保最终替换不跨文件系统；写入前先收紧访问权限。
	file, err := os.CreateTemp(filepath.Dir(path), temporaryPrefix+"*")
	if err != nil {
		return errors.New("IDENTITY_DIRECTORY_UNWRITABLE")
	}
	defer os.Remove(file.Name())
	if err = protectFile(file); err != nil {
		file.Close()
		return err
	}
	if err = writeAndSync(file, encoded); err != nil {
		return err
	}
	return replaceFile(file.Name(), path)
}

// RemoveTemporary 清理目录枚举得到的一个原子替换遗留项，隐藏临时文件命名约定。
//
// name 必须来自 directory 中的目录项名称；非本包临时项返回 false 和 nil。
// 命中临时项时返回 true，删除失败则同时返回底层错误，调用方必须处理。
func RemoveTemporary(directory, name string) (bool, error) {
	if !strings.HasPrefix(name, temporaryPrefix) {
		return false, nil
	}
	return true, os.Remove(filepath.Join(directory, name))
}

// writeAndSync 完整写入并同步文件内容后关闭；任何失败均阻止后续目标替换。
func writeAndSync(file *os.File, encoded []byte) error {
	if _, err := file.Write(encoded); err != nil {
		file.Close()
		return errors.New("IDENTITY_WRITE_FAILED")
	}
	if err := file.Sync(); err != nil {
		file.Close()
		return errors.New("IDENTITY_SYNC_FAILED")
	}
	if err := file.Close(); err != nil {
		return errors.New("IDENTITY_CLOSE_FAILED")
	}
	return nil
}
