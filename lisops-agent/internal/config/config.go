// Package config 校验探针启动配置，并构造强制校验证书的网络客户端。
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

// Config 保存注册端点、连接端点与秘密文件路径，所有外部值在启动边界统一校验。
type Config struct {
	RegistrationURL    string      `json:"registrationUrl"`
	GatewayURL         string      `json:"gatewayUrl"`
	HostID             string      `json:"hostId"`
	Name               string      `json:"name"`
	IdentityFile       string      `json:"identityFile"`
	BootstrapTokenFile string      `json:"bootstrapTokenFile"`
	CAFile             string      `json:"caFile"`
	Metrics            Metrics     `json:"metrics"`
	LogSources         []LogSource `json:"logSources"`
}

// Load 限长读取严格 JSON 配置，解析相对文件路径后执行边界校验。
//
// path 指向配置文件；身份、引导令牌和 CA 的相对路径均以该文件目录为基准。
// 配置超过 65536 字节、字段不符合模型或端点无效时返回错误，调用方不得使用失败结果。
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

// Validate 校验注册与连接端点、主机标识及身份文件，禁止降级到明文传输。
//
// 校验通过返回 nil；失败返回固定配置错误码。本方法不读取秘密文件或发起网络请求。
func (configuration Config) Validate() error {
	if !ValidEndpoint(configuration.RegistrationURL, "https", "/agent/v1/register") || !ValidEndpoint(configuration.GatewayURL, "wss", "/agent/v1/connect") {
		return errors.New("CONFIG_TLS_ENDPOINT_REQUIRED")
	}
	if !protocol.ValidEntityID(configuration.HostID) || strings.TrimSpace(configuration.Name) == "" || len(configuration.Name) > 128 || strings.ContainsAny(configuration.Name, "\r\n\x00") {
		return errors.New("CONFIG_HOST_INVALID")
	}
	if configuration.IdentityFile == "" {
		return errors.New("CONFIG_IDENTITY_FILE_REQUIRED")
	}
	return configuration.validateCollection()
}

// ValidEndpoint 只接受指定协议和路径的端点，拒绝 URL 凭据、查询参数及片段。
//
// scheme 和 path 分别指定期望的协议与精确路径；只有全部限制均满足时返回 true。
func ValidEndpoint(endpoint, scheme, path string) bool {
	parsed, err := url.Parse(endpoint)
	return err == nil && parsed.Scheme == scheme && parsed.Hostname() != "" && parsed.Path == path && parsed.RawPath == "" && parsed.User == nil && parsed.RawQuery == "" && !parsed.ForceQuery && parsed.Fragment == ""
}

// resolveFiles 按配置文件目录补全身份、引导令牌和 CA 的相对路径。
func (configuration *Config) resolveFiles(directory string) {
	for _, path := range []*string{&configuration.IdentityFile, &configuration.BootstrapTokenFile, &configuration.CAFile} {
		if *path != "" && !filepath.IsAbs(*path) {
			*path = filepath.Join(directory, *path)
		}
	}
	if configuration.Metrics.SpoolDirectory == "" {
		configuration.Metrics.SpoolDirectory = configuration.SpoolDirectory()
	}
	if !filepath.IsAbs(configuration.Metrics.SpoolDirectory) {
		configuration.Metrics.SpoolDirectory = filepath.Join(directory, configuration.Metrics.SpoolDirectory)
	}
	for index := range configuration.LogSources {
		if !filepath.IsAbs(configuration.LogSources[index].Directory) {
			configuration.LogSources[index].Directory = filepath.Join(directory, configuration.LogSources[index].Directory)
		}
	}
}

// SpoolDirectory 为每份身份文件分配独立缓冲，模拟器同目录多身份不能交叉改绑。
func (configuration Config) SpoolDirectory() string {
	if configuration.Metrics.SpoolDirectory != "" {
		return configuration.Metrics.SpoolDirectory
	}
	return filepath.Join(filepath.Dir(configuration.IdentityFile), "lisops-spool", filepath.Base(configuration.IdentityFile)+".spool")
}

// HTTPClient 创建执行证书与主机名校验的 TLS 客户端，并限制握手、响应与空闲连接时间。
//
// 配置 CA 文件时将其加入系统信任根；读取或解析失败返回 nil 和固定错误码。
// 客户端不接受重定向；调用方负责释放其空闲连接。
func (configuration Config) HTTPClient() (*http.Client, error) {
	// 保留默认的证书链和主机名校验，不提供跳过验证的配置入口。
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

// rootsFromFile 在系统信任根中追加指定 CA；读取失败或无有效证书时拒绝启动。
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

// rejectRedirect 拒绝重定向，防止注册令牌或身份头被带到未配置的端点。
func rejectRedirect(_ *http.Request, _ []*http.Request) error {
	return errors.New("TLS_REDIRECT_REJECTED")
}
