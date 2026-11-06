// Package runner 仅执行目录内只读命令，集中管理可信可执行文件、进程组和输出预算。
package runner

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"strings"
)

// Command 由命令目录生成，不允许远端传入可执行路径或 shell 文本。
type Command struct {
	ID   string
	Path string
	Args []string
}

// Build 校验目录版本和离散参数，未知路径、脚本及多参数组合全部拒绝。
func Build(id string, version int, arguments []string) (Command, error) {
	paths := map[string]string{"uname": "/usr/bin/uname", "id": "/usr/bin/id"}
	allowed := map[string]map[string]bool{"uname": {"-a": true, "-s": true, "-r": true, "-m": true}, "id": {"-u": true, "-g": true, "-G": true}}
	path, exists := paths[id]
	if !exists || version != 1 || arguments == nil || len(arguments) > 1 {
		return Command{}, errors.New("COMMAND_CATALOG_REJECTED")
	}
	if len(arguments) == 1 && !allowed[id][arguments[0]] {
		return Command{}, errors.New("COMMAND_ARGUMENTS_REJECTED")
	}
	return Command{ID: id, Path: path, Args: append([]string{}, arguments...)}, nil
}

// Hash 固定与控制面相同的规范摘要，参数仅来自无换行的有限目录。
func Hash(command Command) string {
	digest := sha256.Sum256([]byte(command.ID + "\n1\n" + strings.Join(command.Args, "\n")))
	return hex.EncodeToString(digest[:])
}
