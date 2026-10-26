// Package identity 校验探针身份，并通过平台权限约束和原子替换保护秘密文件。
package identity

import (
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

var credentialPattern = regexp.MustCompile(`^lisagent1\.[A-Za-z0-9_-]{43}\.[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.[A-Za-z0-9_-]{43}$`)
var bootstrapPattern = regexp.MustCompile(`^lisreg1\.[A-Za-z0-9_-]{43}\.[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.[A-Za-z0-9_-]{43}$`)

// Identity 保存正式凭据与所属探针、恢复代际，必须以受保护文件存储。
//
// Credential 是可用于鉴权的秘密原文，不得直接写入日志或公共响应。
type Identity struct {
	AgentID            string `json:"agentId"`
	Credential         string `json:"credential"`
	RecoveryGeneration string `json:"recoveryGeneration"`
}

// Validate 检查身份格式，并确保凭据中的探针标识和恢复代际与身份文件一致。
//
// 格式和上下文均有效时返回 nil；本方法只验证本地结构，不代表服务端尚未吊销该凭据。
func (identity Identity) Validate() error {
	if !protocol.ValidID(identity.AgentID) || !credentialPattern.MatchString(identity.Credential) || !protocol.ValidGeneration(identity.RecoveryGeneration) {
		return errors.New("IDENTITY_INVALID")
	}
	segments := strings.Split(identity.Credential, ".")
	if segments[1] != identity.RecoveryGeneration || segments[2] != identity.AgentID {
		return errors.New("IDENTITY_CONTEXT_MISMATCH")
	}
	return nil
}

// Load 从受保护文件限长读取严格 JSON 身份，并校验凭据上下文。
//
// path 指向不超过 4096 字节的身份文件。返回错误时不得使用同时返回的身份值。
// 文件打开失败保留底层错误，调用方可用 errors.Is 判断 os.ErrNotExist 后决定是否首次注册。
func Load(path string) (Identity, error) {
	var identity Identity
	encoded, err := ReadProtected(path, 4096)
	if err != nil {
		return identity, err
	}
	if err = strictjson.Decode(encoded, &identity); err != nil {
		return identity, errors.New("IDENTITY_INVALID_JSON")
	}
	return identity, identity.Validate()
}

// ReadProtected 先校验已打开文件的类型、所有者与权限，再限长读取，避免宽权限秘密被使用。
//
// maximum 指定字节上限；读取成功返回完整内容，权限不合规、超限或读取失败时返回错误。
// 函数始终关闭自己打开的文件，调用方只持有返回的字节。
func ReadProtected(path string, maximum int64) ([]byte, error) {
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

// BootstrapToken 读取受保护的一次性引导令牌，仅接受约定格式。
//
// path 指向不超过 1024 字节的令牌文件；返回值是秘密原文，使用方不得记录到日志。
// 文件不可读、权限不合规或格式无效时返回空字符串和固定错误码。
func BootstrapToken(path string) (string, error) {
	encoded, err := ReadProtected(path, 1024)
	if err != nil {
		return "", errors.New("BOOTSTRAP_FILE_UNREADABLE_OR_UNPROTECTED")
	}
	token := strings.TrimSpace(string(encoded))
	if !bootstrapPattern.MatchString(token) {
		return "", errors.New("BOOTSTRAP_TOKEN_INVALID")
	}
	return token, nil
}

// Store 校验并序列化完整身份，通过受保护的原子替换写入磁盘。
//
// path 的父目录须已存在。身份校验、写入、同步或替换失败时返回错误；
// 替换后的目录同步仍可能失败，因此错误结果不保证目标文件仍保留旧内容。
func Store(path string, identity Identity) error {
	if err := identity.Validate(); err != nil {
		return err
	}
	encoded, err := json.Marshal(identity)
	if err != nil {
		return err
	}
	return ReplaceProtected(path, encoded)
}

// ReplaceProtected 在目标目录准备受保护临时文件，刷盘后替换目标，避免部分写入破坏已有身份。
//
// path 的父目录须已存在，encoded 是要完整保存的秘密字节。
// 函数负责清理临时文件；替换或同步失败返回错误，已完成的替换不会自动回滚。
func ReplaceProtected(path string, encoded []byte) error {
	// 与目标位于同一目录，确保最终替换不跨文件系统；写入前先收紧访问权限。
	file, err := os.CreateTemp(filepath.Dir(path), ".lisops-identity-*")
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
