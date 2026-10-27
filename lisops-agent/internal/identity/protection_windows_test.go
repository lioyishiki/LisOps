package identity

import (
	"path/filepath"
	"testing"

	"golang.org/x/sys/windows"
)

// TestWindowsRejectsUnrelatedUserAndNullDACL 验证 Windows 身份拒绝 Everyone 授权和允许任意访问的 NULL DACL。
func TestWindowsRejectsUnrelatedUserAndNullDACL(t *testing.T) {
	path := filepath.Join(t.TempDir(), "identity.json")
	if err := Store(path, testIdentity("A")); err != nil {
		t.Fatal(err)
	}
	descriptor, err := windows.SecurityDescriptorFromString("D:P(A;;FA;;;WD)")
	if err != nil {
		t.Fatal(err)
	}
	acl, _, err := descriptor.DACL()
	if err != nil {
		t.Fatal(err)
	}
	if err = windows.SetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, acl, nil); err != nil {
		t.Fatal(err)
	}
	if _, err := Load(path); err == nil {
		t.Fatal("Everyone ACL accepted")
	}
	if err = windows.SetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, nil, nil); err != nil {
		t.Fatal(err)
	}
	if _, err := Load(path); err == nil {
		t.Fatal("null DACL accepted")
	}
}
