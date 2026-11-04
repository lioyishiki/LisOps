// Package agent 组合探针配置、持久化身份和连接生命周期。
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
	"github.com/lioyishiki/LisOps/lisops-agent/internal/evidence"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/execution"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/identity"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/metrics"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/registration"
)

// Version 标识当前探针实现版本，供注册声明和部署核对使用。
const Version = "0.6.0"

// Run 加载或注册探针身份并维持正式连接，退出时释放 HTTP 空闲连接。
//
// ctx 控制身份注册和连接生命周期；取消连接循环时正常返回 nil。
// 配置、基础信息采集或身份准备失败时返回对应错误，不进入重连循环。
func Run(ctx context.Context, configuration config.Config, logger *slog.Logger) error {
	client, err := NewClient(ctx, configuration, logger)
	if err != nil {
		return err
	}
	defer client.HTTPClient.CloseIdleConnections()
	return client.Run(ctx)
}

// NewClient 组合已校验配置、主机基础信息、TLS 客户端和持久化身份。
//
// ctx 约束首次注册请求，logger 供随后启动的连接循环记录脱敏事件。
// 成功返回已准备身份但尚未连接的客户端；调用方负责在使用后释放 HTTP 空闲连接。
// 准备失败返回 nil 和错误，并释放已创建的 HTTP 空闲连接。
func NewClient(ctx context.Context, configuration config.Config, logger *slog.Logger) (*connection.Client, error) {
	if err := configuration.Validate(); err != nil {
		return nil, err
	}
	basic, err := Basic()
	if err != nil {
		return nil, err
	}
	if len(configuration.LogSources) > 0 {
		basic.Capabilities = append(basic.Capabilities, "LOG_WINDOW")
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
	spoolDirectory := configuration.SpoolDirectory()
	spool, err := metrics.OpenSpool(spoolDirectory)
	if err != nil {
		client.CloseIdleConnections()
		return nil, err
	}
	if err := spool.Bind(configuration.HostID, enrolled.AgentID); err != nil {
		client.CloseIdleConnections()
		return nil, err
	}
	collection := &metrics.Runtime{Collector: metrics.NewCollector(configuration.Metrics), Spool: spool, HostID: configuration.HostID, AgentID: enrolled.AgentID, Logger: logger}
	executor, err := execution.NewRuntime(execution.Directory(configuration.IdentityFile), execution.Binding{HostID: configuration.HostID, AgentID: enrolled.AgentID, RecoveryGeneration: enrolled.RecoveryGeneration})
	if err != nil {
		client.CloseIdleConnections()
		return nil, err
	}
	return &connection.Client{Endpoint: configuration.GatewayURL, HTTPClient: client, Identity: enrolled, Basic: basic, Logger: logger, HostID: configuration.HostID, Metrics: collection, Evidence: &evidence.Dispatcher{Sources: configuration.LogSources}, Execution: executor}, nil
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

// Basic 采集受支持平台的主机名和版本，声明真实实现的心跳、指标与进程证据能力。
//
// 仅支持 Linux 和 Windows 的 amd64 架构；平台不受支持或主机名不可用时返回错误。
func Basic() (protocol.BasicInfo, error) {
	if runtime.GOARCH != "amd64" || runtime.GOOS != "linux" && runtime.GOOS != "windows" {
		return protocol.BasicInfo{}, errors.New("PLATFORM_UNSUPPORTED")
	}
	hostname, err := os.Hostname()
	if err != nil || hostname == "" {
		return protocol.BasicInfo{}, errors.New("HOSTNAME_UNAVAILABLE")
	}
	capabilities := []string{"BASIC_INFO", "HEARTBEAT", "METRICS", "PROCESS_SNAPSHOT"}
	if runtime.GOOS == "linux" {
		capabilities = append(capabilities, "TASK_EXECUTION")
	}
	return protocol.BasicInfo{Platform: runtime.GOOS + "-" + runtime.GOARCH, Hostname: hostname, AgentVersion: Version, Capabilities: capabilities}, nil
}
