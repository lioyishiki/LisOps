package registration

import (
	"context"
	"encoding/json"
	"encoding/pem"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/identity"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/securefile"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

// TestRegistrationOverTrustedHTTPS 验证真实可信 HTTPS 注册保留请求字段，并返回完全匹配的正式身份。
func TestRegistrationOverTrustedHTTPS(t *testing.T) {
	generation := strings.Repeat("A", 43)
	agentID := "00000000-0000-4000-8000-000000000001"
	bootstrap := "lisreg1." + generation + "." + agentID + "." + strings.Repeat("B", 43)
	expected := identity.Identity{AgentID: agentID, RecoveryGeneration: generation, Credential: "lisagent1." + generation + "." + agentID + "." + strings.Repeat("C", 43)}
	var requestVerified atomic.Bool
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
		if request.Method != http.MethodPost || request.URL.Path != "/agent/v1/register" || request.URL.RawQuery != "" || request.Header.Get("Content-Type") != "application/json" {
			t.Error("invalid registration request")
			w.WriteHeader(400)
			return
		}
		var received Request
		if err := json.NewDecoder(request.Body).Decode(&received); err != nil {
			t.Error(err)
			w.WriteHeader(400)
			return
		}
		if received.BootstrapToken != bootstrap || received.HostID != agentID || received.Platform != "windows-amd64" || len(received.Capabilities) != 2 {
			t.Error("registration payload did not preserve contract")
			w.WriteHeader(400)
			return
		}
		requestVerified.Store(true)
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusCreated)
		json.NewEncoder(w).Encode(expected)
	}))
	defer server.Close()
	directory := t.TempDir()
	bootstrapPath := filepath.Join(directory, "bootstrap.token")
	if err := securefile.Replace(bootstrapPath, []byte(bootstrap)); err != nil {
		t.Fatal(err)
	}
	caPath := filepath.Join(directory, "ca.pem")
	os.WriteFile(caPath, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: server.Certificate().Raw}), 0600)
	configuration := config.Config{RegistrationURL: server.URL + "/agent/v1/register", HostID: agentID, Name: "agent", BootstrapTokenFile: bootstrapPath, CAFile: caPath}
	client, err := configuration.HTTPClient()
	if err != nil {
		t.Fatal(err)
	}
	defer client.CloseIdleConnections()
	enrolled, err := Register(context.Background(), configuration, client, protocol.BasicInfo{Platform: "windows-amd64", Capabilities: []string{"BASIC_INFO", "HEARTBEAT"}})
	if err != nil || enrolled != expected || !requestVerified.Load() {
		t.Fatal("registration did not return exact identity", err)
	}
}

// TestDuplicateAndWrongIdentityResponseRejected 验证重复身份字段在注册响应解码边界被拒绝。
func TestDuplicateAndWrongIdentityResponseRejected(t *testing.T) {
	var enrolled identity.Identity
	if err := strictjson.Decode([]byte(`{"agentId":"one","agentId":"two","credential":"secret","recoveryGeneration":"none"}`), &enrolled); err == nil {
		t.Fatal("duplicate response accepted")
	}
}
