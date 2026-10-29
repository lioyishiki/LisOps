package securefile

import (
	"errors"
	"os"
	"path/filepath"
	"testing"
)

// TestProtectedReplacementAndReadBounds 验证原子更新、精确长度边界和缺失文件错误合同。
func TestProtectedReplacementAndReadBounds(t *testing.T) {
	path := filepath.Join(t.TempDir(), "record.json")
	if _, err := Read(path, 3); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("missing file must preserve os.ErrNotExist", err)
	}
	for _, content := range []string{"old", "new"} {
		if err := Replace(path, []byte(content)); err != nil {
			t.Fatal(err)
		}
		encoded, err := Read(path, int64(len(content)))
		if err != nil || string(encoded) != content {
			t.Fatal("protected replacement failed round-trip", err)
		}
	}
	if _, err := Read(path, 2); err == nil || err.Error() != "PROTECTED_FILE_UNREADABLE" {
		t.Fatal("oversized protected file did not preserve failure code", err)
	}
}

// TestTemporaryCleanupPreservesLegacyNamesAndOtherFiles 验证历史临时文件可清理且普通文件保持不变。
func TestTemporaryCleanupPreservesLegacyNamesAndOtherFiles(t *testing.T) {
	directory := t.TempDir()
	for _, name := range []string{".lisops-identity-interrupted", "state.json"} {
		if err := os.WriteFile(filepath.Join(directory, name), []byte("retained"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	if removed, err := RemoveTemporary(directory, ".lisops-identity-interrupted"); !removed || err != nil {
		t.Fatal("legacy temporary file was not removed", err)
	}
	if removed, err := RemoveTemporary(directory, "state.json"); removed || err != nil {
		t.Fatal("ordinary record was treated as temporary", err)
	}
	if _, err := os.Stat(filepath.Join(directory, "state.json")); err != nil {
		t.Fatal("ordinary record was removed", err)
	}
}

// TestTemporaryCleanupReportsRemovalFailure 验证临时项删除失败不会被当成非临时文件忽略。
func TestTemporaryCleanupReportsRemovalFailure(t *testing.T) {
	directory := t.TempDir()
	name := ".lisops-identity-nonempty"
	if err := os.Mkdir(filepath.Join(directory, name), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(directory, name, "record"), []byte("retained"), 0600); err != nil {
		t.Fatal(err)
	}
	if temporary, err := RemoveTemporary(directory, name); !temporary || err == nil {
		t.Fatal("temporary removal failure was hidden", err)
	}
}
