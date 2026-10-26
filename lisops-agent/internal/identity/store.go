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

type Identity struct {
	AgentID            string `json:"agentId"`
	Credential         string `json:"credential"`
	RecoveryGeneration string `json:"recoveryGeneration"`
}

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

func ReplaceProtected(path string, encoded []byte) error {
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
