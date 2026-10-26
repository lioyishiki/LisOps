package connection

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"time"

	"github.com/coder/websocket"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/identity"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
)

type Client struct {
	Endpoint   string
	HTTPClient *http.Client
	Identity   identity.Identity
	Basic      protocol.BasicInfo
	Logger     *slog.Logger
	Statistics Statistics
	lastEpoch  uint64
}

func (client *Client) Run(ctx context.Context) error {
	return client.run(ctx, 10*time.Second)
}

// RunStress is called only by the separate explicitly selected simulator profile.
func (client *Client) RunStress(ctx context.Context) error {
	return client.run(ctx, time.Second)
}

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
	socket.SetReadLimit(protocol.MaxFrameBytes)
	session, err := client.ready(ctx, socket)
	if err != nil {
		return err
	}
	backoff.Reset()
	session.heartbeatInterval = heartbeatInterval
	client.Logger.Info("agent connection authenticated", "agentId", client.Identity.AgentID, "connectionEpoch", session.epoch)
	return session.run(ctx)
}

func failureCode(err error) string {
	if err == nil {
		return "CONNECTION_CLOSED"
	}
	// Library errors may contain a handshake URL; only fixed internal codes leave this boundary.
	switch err.Error() {
	case "TLS_HOSTNAME_MISMATCH", "TLS_CA_UNTRUSTED", "TLS_CERTIFICATE_EXPIRED", "TLS_CERTIFICATE_INVALID", "TLS_OR_NETWORK_FAILED", "READY_INVALID", "FRAME_REJECTED", "CONNECTION_READ_FAILED", "CONNECTION_WRITE_FAILED", "HEARTBEAT_ACK_TIMEOUT":
		return err.Error()
	default:
		return "CONNECTION_FAILED"
	}
}
