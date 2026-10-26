package agent

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"os"
	"runtime"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/connection"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/identity"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/registration"
)

const Version = "0.4.0"

// Run 加载或注册探针身份并维持正式连接，退出时释放 HTTP 空闲连接。
func Run(ctx context.Context, configuration config.Config, logger *slog.Logger) error {
	client, err := NewClient(ctx, configuration, logger)
	if err != nil {
		return err
	}
	defer client.HTTPClient.CloseIdleConnections()
	return client.Run(ctx)
}

// NewClient 组合已校验配置、主机基础信息、TLS 客户端和持久化身份。
func NewClient(ctx context.Context, configuration config.Config, logger *slog.Logger) (*connection.Client, error) {
	if err := configuration.Validate(); err != nil {
		return nil, err
	}
	basic, err := Basic()
	if err != nil {
		return nil, err
	}
	client, err := configuration.HTTPClient()
	if err != nil {
		return nil, err
	}
	enrolled, err := enroll(ctx, configuration, client, basic)
	if err != nil {
		client.CloseIdleConnections()
		return nil, identityFailure(err)
	}
	return &connection.Client{Endpoint: configuration.GatewayURL, HTTPClient: client, Identity: enrolled, Basic: basic, Logger: logger}, nil
}

// enroll 优先使用受保护的已有身份；仅文件不存在时注册，避免无效身份触发重复注册。
func enroll(ctx context.Context, configuration config.Config, client *http.Client, basic protocol.BasicInfo) (identity.Identity, error) {
	enrolled, err := identity.Load(configuration.IdentityFile)
	// 权限不足、身份损坏或校验失败均直接返回，只有确实不存在才允许消费引导令牌。
	if !errors.Is(err, os.ErrNotExist) {
		return enrolled, err
	}
	enrolled, err = registration.Register(ctx, configuration, client, basic)
	if err != nil {
		return enrolled, err
	}
	return enrolled, identity.Store(configuration.IdentityFile, enrolled)
}

// identityFailure 隐藏文件系统错误中的具体路径，保留对外可识别的身份失败码。
func identityFailure(err error) error {
	var pathError *os.PathError
	if errors.As(err, &pathError) {
		return errors.New("IDENTITY_FILE_UNREADABLE")
	}
	return err
}

// Basic 采集受支持平台的主机名和版本，仅声明当前实现的基础信息与心跳能力。
func Basic() (protocol.BasicInfo, error) {
	if runtime.GOARCH != "amd64" || runtime.GOOS != "linux" && runtime.GOOS != "windows" {
		return protocol.BasicInfo{}, errors.New("PLATFORM_UNSUPPORTED")
	}
	hostname, err := os.Hostname()
	if err != nil || hostname == "" {
		return protocol.BasicInfo{}, errors.New("HOSTNAME_UNAVAILABLE")
	}
	return protocol.BasicInfo{Platform: runtime.GOOS + "-" + runtime.GOARCH, Hostname: hostname, AgentVersion: Version, Capabilities: []string{"BASIC_INFO", "HEARTBEAT"}}, nil
}
