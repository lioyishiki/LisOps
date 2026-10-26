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
type Identity struct {
	AgentID            string `json:"agentId"`
	Credential         string `json:"credential"`
	RecoveryGeneration string `json:"recoveryGeneration"`
}

// Validate 检查身份格式，并确保凭据中的探针标识和恢复代际与身份文件一致。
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
