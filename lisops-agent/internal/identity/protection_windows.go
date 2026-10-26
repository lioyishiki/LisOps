package identity

import (
	"errors"
	"os"
	"unsafe"

	"golang.org/x/sys/windows"
)

func currentSID() (*windows.SID, error) {
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return nil, err
	}
	return user.User.Sid, nil
}

func protectFile(file *os.File) error {
	sid, err := currentSID()
	if err != nil {
		return errors.New("IDENTITY_ACL_ACCOUNT_UNAVAILABLE")
	}
	descriptor, err := windows.SecurityDescriptorFromString("D:P(A;;FA;;;" + sid.String() + ")(A;;FA;;;BA)(A;;FA;;;SY)")
	if err != nil {
		return err
	}
	acl, _, err := descriptor.DACL()
	if err != nil {
		return err
	}
	return windows.SetNamedSecurityInfo(file.Name(), windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, acl, nil)
}

func validateProtection(file *os.File) error {
	metadata, err := file.Stat()
	if err != nil || !metadata.Mode().IsRegular() {
		return errors.New("IDENTITY_NOT_REGULAR_FILE")
	}
	descriptor, err := windows.GetSecurityInfo(windows.Handle(file.Fd()), windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION|windows.OWNER_SECURITY_INFORMATION)
	if err != nil {
		return errors.New("IDENTITY_ACL_UNREADABLE")
	}
	return validateDescriptor(descriptor)
}

func validateDescriptor(descriptor *windows.SECURITY_DESCRIPTOR) error {
	acl, _, err := descriptor.DACL()
	if err != nil || acl == nil {
		return errors.New("IDENTITY_ACL_TOO_BROAD")
	}
	sid, err := currentSID()
	if err != nil {
		return err
	}
	owner, _, err := descriptor.Owner()
	if err != nil || owner == nil || !allowedSID(owner, sid) {
		return errors.New("IDENTITY_OWNER_MISMATCH")
	}
	for index := uint32(0); index < uint32(acl.AceCount); index++ {
		if err = validateACE(acl, index, sid); err != nil {
			return err
		}
	}
	return nil
}

func validateACE(acl *windows.ACL, index uint32, current *windows.SID) error {
	var ace *windows.ACCESS_ALLOWED_ACE
	if err := windows.GetAce(acl, index, &ace); err != nil {
		return err
	}
	if ace.Header.AceType == windows.ACCESS_DENIED_ACE_TYPE {
		return nil
	}
	if ace.Header.AceType != windows.ACCESS_ALLOWED_ACE_TYPE {
		return errors.New("IDENTITY_ACL_UNSUPPORTED_ACE")
	}
	trustee := (*windows.SID)(unsafe.Pointer(&ace.SidStart))
	if !allowedSID(trustee, current) {
		return errors.New("IDENTITY_ACL_TOO_BROAD")
	}
	return nil
}

func allowedSID(candidate, current *windows.SID) bool {
	return candidate.Equals(current) || candidate.IsWellKnown(windows.WinBuiltinAdministratorsSid) || candidate.IsWellKnown(windows.WinLocalSystemSid)
}

func replaceFile(source, target string) error {
	from, err := windows.UTF16PtrFromString(source)
	if err != nil {
		return err
	}
	to, err := windows.UTF16PtrFromString(target)
	if err != nil {
		return err
	}
	if err = windows.MoveFileEx(from, to, windows.MOVEFILE_REPLACE_EXISTING|windows.MOVEFILE_WRITE_THROUGH); err != nil {
		return errors.New("IDENTITY_REPLACE_FAILED")
	}
	return nil
}
