// Package connection 管理已鉴权的 WSS 会话、心跳确认、防重放与可取消重连。
package connection

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"time"

	"github.com/coder/websocket"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/evidence"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/execution"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/identity"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/metrics"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
)

// Client 持有单个探针的身份与连接状态，并在重连间保留最近已接受的连接代次。
//
// 同一客户端的连接循环必须串行运行；Statistics 支持运行期间的并发观测。
type Client struct {
	Endpoint   string
	HTTPClient *http.Client
	Identity   identity.Identity
	Basic      protocol.BasicInfo
	Logger     *slog.Logger
	Statistics Statistics
	lastEpoch  uint64
	HostID     string
	Metrics    *metrics.Runtime
	Evidence   *evidence.Dispatcher
	Execution  *execution.Runtime
}

// Run 以正式十秒心跳周期运行探针，直至调用方取消。
//
// ctx 取消时返回 nil；端点或身份不合法时返回错误。
// 会话故障在内部记录脱敏错误并退避重连，不作为单次连接错误直接返回。
func (client *Client) Run(ctx context.Context) error {
	return client.runWithCollection(ctx, 10*time.Second)
}

// RunStress 仅供独立模拟器的显式压测模式使用，以一秒心跳验证连接负载。
//
// 取消与错误返回约定和 Run 相同；生产探针入口应使用 Run 的正式心跳周期。
func (client *Client) RunStress(ctx context.Context) error {
	return client.runWithCollection(ctx, time.Second)
}

// runWithCollection 将离线采样和网络重连分开，持久化故障终止采集并返回明确错误。
func (client *Client) runWithCollection(ctx context.Context, interval time.Duration) (runErr error) {
	if client.Execution != nil {
		client.Execution.Start(ctx)
		defer func() { runErr = errors.Join(runErr, client.Execution.Close()) }()
	}
	if client.Metrics == nil {
		return client.run(ctx, interval)
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	finished := make(chan error, 1)
	go func() {
		err := client.Metrics.Run(ctx)
		finished <- err
		if err != nil {
			cancel()
		}
	}()
	connectionErr := client.run(ctx, interval)
	cancel()
	collectionErr := <-finished
	if collectionErr != nil {
		return collectionErr
	}
	return connectionErr
}

// run 校验连接身份后持续建立会话，失败时记录脱敏原因并执行可取消的退避。
func (client *Client) run(ctx context.Context, heartbeatInterval time.Duration) error {
	if !config.ValidEndpoint(client.Endpoint, "wss", "/agent/v1/connect") {
		return errors.New("CONFIG_TLS_ENDPOINT_REQUIRED")
	}
	if err := client.Identity.Validate(); err != nil {
		return err
	}
	backoff := NewBackoff()
	for ctx.Err() == nil {
		err := client.connect(ctx, backoff, heartbeatInterval)
		if ctx.Err() != nil {
			return nil
		}
		client.Statistics.failures.Add(1)
		delay := backoff.Next()
		client.Logger.Warn("agent connection unavailable", "code", failureCode(err), "retrySeconds", delay.Seconds())
		if wait(ctx, delay) != nil {
			return nil
		}
	}
	return nil
}

// connect 通过鉴权头建立 WSS，完成 READY 校验后运行会话并统一释放连接。
func (client *Client) connect(ctx context.Context, backoff *Backoff, heartbeatInterval time.Duration) error {
	headers := http.Header{"Authorization": {"Bearer " + client.Identity.Credential}, "X-Lisops-Agent-Id": {client.Identity.AgentID}}
	dialContext, cancel := context.WithTimeout(ctx, 15*time.Second)
	client.Statistics.dials.Add(1)
	socket, response, err := websocket.Dial(dialContext, client.Endpoint, &websocket.DialOptions{HTTPClient: client.HTTPClient, HTTPHeader: headers})
	cancel()
	if err != nil {
		if response != nil && response.Body != nil {
			response.Body.Close()
		}
		return config.NetworkFailure(err)
	}
	defer socket.CloseNow()
	client.Statistics.active.Add(1)
	defer client.Statistics.active.Add(-1)
	// 限制分片重组后的完整 WebSocket 消息，防止通过拆分片段绕过容量上限。
	socket.SetReadLimit(protocol.MaxFrameBytes)
	session, err := client.ready(ctx, socket)
	if err != nil {
		return err
	}
	// 只有收到并校验有效 READY 才视为连接恢复，单纯 TCP/TLS 成功不重置退避。
	backoff.Reset()
	session.heartbeatInterval = heartbeatInterval
	client.Logger.Info("agent connection authenticated", "agentId", client.Identity.AgentID, "connectionEpoch", session.epoch)
	return session.run(ctx)
}

// failureCode 限制日志可输出的错误码，防止第三方库异常泄露握手 URL。
func failureCode(err error) string {
	if err == nil {
		return "CONNECTION_CLOSED"
	}
	// 第三方错误可能带有握手 URL，此边界仅允许固定内部错误码进入日志。
	switch err.Error() {
	case "TLS_HOSTNAME_MISMATCH", "TLS_CA_UNTRUSTED", "TLS_CERTIFICATE_EXPIRED", "TLS_CERTIFICATE_INVALID", "TLS_OR_NETWORK_FAILED", "READY_INVALID", "FRAME_REJECTED", "CONNECTION_READ_FAILED", "CONNECTION_WRITE_FAILED", "HEARTBEAT_ACK_TIMEOUT":
		return err.Error()
	default:
		return "CONNECTION_FAILED"
	}
}
