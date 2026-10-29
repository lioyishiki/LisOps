package identity

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// testIdentity 构造可区分秘密但标识与代际固定的合法测试身份。
func testIdentity(secret string) Identity {
	agentID := "240000000000000001"
	generation := strings.Repeat("A", 43)
	return Identity{AgentID: agentID, Credential: "lisagent2." + generation + "." + agentID + "." + strings.Repeat(secret, 43), RecoveryGeneration: generation}
}

// TestAtomicProtectedIdentityRoundTripAndInterruptedPreparation 验证受保护身份读写、原子更新及准备中断或无效更新不破坏旧身份。
func TestAtomicProtectedIdentityRoundTripAndInterruptedPreparation(t *testing.T) {
	path := filepath.Join(t.TempDir(), "identity.json")
	previous := testIdentity("A")
	if err := Store(path, previous); err != nil {
		t.Fatal(err)
	}
	loaded, err := Load(path)
	if err != nil || loaded != previous {
		t.Fatal("protected identity failed round-trip", err)
	}
	if err := os.WriteFile(filepath.Join(filepath.Dir(path), ".lisops-identity-interrupted"), []byte(`{"agentId":`), 0600); err != nil {
		t.Fatal(err)
	}
	loaded, err = Load(path)
	if err != nil || loaded != previous {
		t.Fatal("interrupted preparation corrupted previous identity", err)
	}
	updated := testIdentity("B")
	if err := Store(path, updated); err != nil {
		t.Fatal(err)
	}
	loaded, err = Load(path)
	if err != nil || loaded != updated {
		t.Fatal("replacement was not complete", err)
	}
	if err := Store(path, Identity{}); err == nil {
		t.Fatal("invalid replacement accepted")
	}
	loaded, err = Load(path)
	if err != nil || loaded != updated {
		t.Fatal("invalid replacement altered existing identity")
	}
}

// TestIdentityContextMustMatchCredential 验证身份标识与凭据内嵌标识不一致时拒绝使用。
func TestIdentityContextMustMatchCredential(t *testing.T) {
	identity := testIdentity("A")
	identity.AgentID = "240000000000000002"
	if identity.Validate() == nil {
		t.Fatal("identity mismatching credential accepted")
	}
}

// TestVersionTwoCredentialRejectsOldOrNoncanonicalEntities 保证新凭据版本不会接受旧身份或数字别名。
func TestVersionTwoCredentialRejectsOldOrNoncanonicalEntities(t *testing.T) {
	valid := testIdentity("A")
	for _, agentID := range []string{"0", "01", "9223372036854775808", "00000000-0000-4000-8000-000000000001"} {
		candidate := valid
		candidate.AgentID = agentID
		candidate.Credential = strings.Replace(valid.Credential, valid.AgentID, agentID, 1)
		if candidate.Validate() == nil {
			t.Fatalf("invalid credential identity accepted: %q", agentID)
		}
	}
	valid.Credential = strings.Replace(valid.Credential, "lisagent2.", "lisagent1.", 1)
	if valid.Validate() == nil {
		t.Fatal("old credential version accepted")
	}
}
