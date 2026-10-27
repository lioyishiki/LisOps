package config

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// TestStrictConfigAndTLSEndpoints 验证严格配置拒绝明文端点、重复字段、查询参数与不支持的安全开关。
func TestStrictConfigAndTLSEndpoints(t *testing.T) {
	valid := `{"registrationUrl":"https://control.example/agent/v1/register","gatewayUrl":"wss://gateway.example/agent/v1/connect","hostId":"00000000-0000-4000-8000-0000000000ab","name":"node","identityFile":"identity.json","bootstrapTokenFile":"bootstrap.token","caFile":"ca.pem"}`
	path := filepath.Join(t.TempDir(), "agent.json")
	if err := os.WriteFile(path, []byte(valid), 0600); err != nil {
		t.Fatal(err)
	}
	configuration, err := Load(path)
	if err != nil || !filepath.IsAbs(configuration.IdentityFile) {
		t.Fatal("valid configuration failed", err)
	}
	for _, malformed := range []string{
		strings.Replace(valid, "https://", "http://", 1),
		strings.Replace(valid, "wss://", "ws://", 1),
		strings.Replace(valid, "00000000-0000-4000-8000-0000000000ab", "00000000-0000-4000-8000-0000000000AB", 1),
		strings.Replace(valid, "00000000-0000-4000-8000-0000000000ab", "host-1", 1),
		strings.Replace(valid, "00000000-0000-4000-8000-0000000000ab", "000000000000400080000000000000ab", 1),
		strings.Replace(valid, `"identityFile":"identity.json"`, `"identityFile":""`, 1),
		strings.Replace(valid, `"name":"node"`, `"name":"node","name":"other"`, 1),
		strings.Replace(valid, `"name":"node"`, `"insecureSkipVerify":true,"name":"node"`, 1),
		strings.Replace(valid, "/agent/v1/connect", "/agent/v1/connect?credential=forbidden", 1),
		`{"broken":`,
	} {
		os.WriteFile(path, []byte(malformed), 0600)
		if _, err := Load(path); err == nil {
			t.Fatal("invalid configuration accepted")
		}
	}
}

// TestRealTLSValidation 通过真实 TLS 握手验证可信、未知 CA、主机名错误和证书过期场景。
func TestRealTLSValidation(t *testing.T) {
	for _, scenario := range []struct {
		name    string
		dns     string
		expired bool
		trusted bool
		want    string
	}{
		{"trusted", "", false, true, ""},
		{"untrusted", "", false, false, "TLS_CA_UNTRUSTED"},
		{"hostname", "wrong.example", false, true, "TLS_HOSTNAME_MISMATCH"},
		{"expired", "", true, true, "TLS_CERTIFICATE_EXPIRED"},
	} {
		t.Run(scenario.name, func(t *testing.T) {
			certificate, encoded := testCertificate(t, scenario.dns, scenario.expired)
			server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusNoContent) }))
			server.TLS = &tls.Config{Certificates: []tls.Certificate{certificate}}
			server.StartTLS()
			defer server.Close()
			configuration := Config{}
			if scenario.trusted {
				configuration.CAFile = filepath.Join(t.TempDir(), "ca.pem")
				os.WriteFile(configuration.CAFile, encoded, 0600)
			}
			client, err := configuration.HTTPClient()
			if err != nil {
				t.Fatal(err)
			}
			defer client.CloseIdleConnections()
			response, err := client.Get(server.URL)
			if scenario.want == "" {
				if err != nil {
					t.Fatal(err)
				}
				response.Body.Close()
			} else if err == nil || NetworkFailure(err).Error() != scenario.want {
				t.Fatalf("expected %s, received %v", scenario.want, err)
			}
		})
	}
}

// testCertificate 生成指定域名与有效期的测试证书，供 TLS 正反例独立使用。
func testCertificate(t *testing.T, dns string, expired bool) (tls.Certificate, []byte) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	before, after := time.Now().Add(-time.Hour), time.Now().Add(time.Hour)
	if expired {
		before, after = time.Now().Add(-2*time.Hour), time.Now().Add(-time.Hour)
	}
	certificate := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "agent test"}, NotBefore: before, NotAfter: after, KeyUsage: x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}, BasicConstraintsValid: true, IsCA: true}
	if dns == "" {
		certificate.IPAddresses = []net.IP{net.IPv4(127, 0, 0, 1)}
	} else {
		certificate.DNSNames = []string{dns}
	}
	der, err := x509.CreateCertificate(rand.Reader, certificate, certificate, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	privateDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	encoded := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	pair, err := tls.X509KeyPair(encoded, pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: privateDER}))
	if err != nil {
		t.Fatal(err)
	}
	return pair, encoded
}
