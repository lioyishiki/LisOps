package config

import (
	"crypto/tls"
	"crypto/x509"
	"errors"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

type Config struct {
	RegistrationURL    string `json:"registrationUrl"`
	GatewayURL         string `json:"gatewayUrl"`
	HostID             string `json:"hostId"`
	Name               string `json:"name"`
	IdentityFile       string `json:"identityFile"`
	BootstrapTokenFile string `json:"bootstrapTokenFile"`
	CAFile             string `json:"caFile"`
}

func Load(path string) (Config, error) {
	var configuration Config
	file, err := os.Open(path)
	if err != nil {
		return configuration, errors.New("CONFIG_UNREADABLE")
	}
	defer file.Close()
	encoded, err := io.ReadAll(io.LimitReader(file, 65537))
	if err != nil || len(encoded) > 65536 {
		return configuration, errors.New("CONFIG_TOO_LARGE")
	}
	if err = strictjson.Decode(encoded, &configuration); err != nil {
		return configuration, errors.New("CONFIG_INVALID_JSON")
	}
	configuration.resolveFiles(filepath.Dir(path))
	return configuration, configuration.Validate()
}

func (configuration Config) Validate() error {
	if !ValidEndpoint(configuration.RegistrationURL, "https", "/agent/v1/register") || !ValidEndpoint(configuration.GatewayURL, "wss", "/agent/v1/connect") {
		return errors.New("CONFIG_TLS_ENDPOINT_REQUIRED")
	}
	if !protocol.ValidID(configuration.HostID) || strings.TrimSpace(configuration.Name) == "" || len(configuration.Name) > 128 || strings.ContainsAny(configuration.Name, "\r\n\x00") {
		return errors.New("CONFIG_HOST_INVALID")
	}
	if configuration.IdentityFile == "" {
		return errors.New("CONFIG_IDENTITY_FILE_REQUIRED")
	}
	return nil
}

func ValidEndpoint(endpoint, scheme, path string) bool {
	parsed, err := url.Parse(endpoint)
	return err == nil && parsed.Scheme == scheme && parsed.Hostname() != "" && parsed.Path == path && parsed.RawPath == "" && parsed.User == nil && parsed.RawQuery == "" && !parsed.ForceQuery && parsed.Fragment == ""
}

func (configuration *Config) resolveFiles(directory string) {
	for _, path := range []*string{&configuration.IdentityFile, &configuration.BootstrapTokenFile, &configuration.CAFile} {
		if *path != "" && !filepath.IsAbs(*path) {
			*path = filepath.Join(directory, *path)
		}
	}
}

func (configuration Config) HTTPClient() (*http.Client, error) {
	tlsConfiguration := &tls.Config{MinVersion: tls.VersionTLS12}
	if configuration.CAFile != "" {
		roots, err := rootsFromFile(configuration.CAFile)
		if err != nil {
			return nil, err
		}
		tlsConfiguration.RootCAs = roots
	}
	transport := &http.Transport{TLSClientConfig: tlsConfiguration, TLSHandshakeTimeout: 10 * time.Second, ResponseHeaderTimeout: 10 * time.Second, MaxIdleConns: 2, IdleConnTimeout: 30 * time.Second}
	return &http.Client{Transport: transport, CheckRedirect: rejectRedirect}, nil
}

func rootsFromFile(path string) (*x509.CertPool, error) {
	certificatePEM, err := os.ReadFile(path)
	if err != nil {
		return nil, errors.New("TLS_CA_UNREADABLE")
	}
	roots, err := x509.SystemCertPool()
	if err != nil {
		return nil, errors.New("TLS_SYSTEM_CA_UNAVAILABLE")
	}
	if !roots.AppendCertsFromPEM(certificatePEM) {
		return nil, errors.New("TLS_CA_INVALID")
	}
	return roots, nil
}

func rejectRedirect(_ *http.Request, _ []*http.Request) error {
	return errors.New("TLS_REDIRECT_REJECTED")
}
