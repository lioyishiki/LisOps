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

func Run(ctx context.Context, configuration config.Config, logger *slog.Logger) error {
	client, err := NewClient(ctx, configuration, logger)
	if err != nil {
		return err
	}
	defer client.HTTPClient.CloseIdleConnections()
	return client.Run(ctx)
}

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

func enroll(ctx context.Context, configuration config.Config, client *http.Client, basic protocol.BasicInfo) (identity.Identity, error) {
	enrolled, err := identity.Load(configuration.IdentityFile)
	if !errors.Is(err, os.ErrNotExist) {
		return enrolled, err
	}
	enrolled, err = registration.Register(ctx, configuration, client, basic)
	if err != nil {
		return enrolled, err
	}
	return enrolled, identity.Store(configuration.IdentityFile, enrolled)
}

func identityFailure(err error) error {
	var pathError *os.PathError
	if errors.As(err, &pathError) {
		return errors.New("IDENTITY_FILE_UNREADABLE")
	}
	return err
}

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
