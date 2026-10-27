package identity

import (
	"os"
	"path/filepath"
	"testing"
)

// TestLinuxRejectsBroadPermissions 验证 Linux 身份默认权限为 0600，并拒绝允许组读取的文件。
func TestLinuxRejectsBroadPermissions(t *testing.T) {
	path := filepath.Join(t.TempDir(), "identity.json")
	if err := Store(path, testIdentity("A")); err != nil {
		t.Fatal(err)
	}
	metadata, err := os.Stat(path)
	if err != nil || metadata.Mode().Perm() != 0600 {
		t.Fatal("identity must use0600", err)
	}
	if err := os.Chmod(path, 0640); err != nil {
		t.Fatal(err)
	}
	if _, err := Load(path); err == nil {
		t.Fatal("group-readable identity accepted")
	}
}
