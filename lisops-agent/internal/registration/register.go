package registration

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/identity"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

// Request 承载一次性引导注册所需的主机归属与能力声明，不复用正式连接凭据。
type Request struct {
	HostID         string   `json:"hostId"`
	BootstrapToken string   `json:"bootstrapToken"`
	Name           string   `json:"name"`
	Platform       string   `json:"platform"`
	Capabilities   []string `json:"capabilities"`
}

// Register 读取一次性引导令牌，通过有界 HTTPS 请求换取正式探针身份。
func Register(ctx context.Context, configuration config.Config, client *http.Client, basic protocol.BasicInfo) (identity.Identity, error) {
	var enrolled identity.Identity
	token, err := identity.BootstrapToken(configuration.BootstrapTokenFile)
	if err != nil {
		return enrolled, err
	}
	request := Request{HostID: configuration.HostID, BootstrapToken: token, Name: configuration.Name, Platform: basic.Platform, Capabilities: basic.Capabilities}
	encoded, err := json.Marshal(request)
	if err != nil {
		return enrolled, errors.New("REGISTRATION_ENCODE_FAILED")
	}
	ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	return exchange(ctx, configuration.RegistrationURL, client, encoded)
}

// exchange 发送注册请求，仅接受成功且大小、字段和凭据上下文均有效的响应。
func exchange(ctx context.Context, endpoint string, client *http.Client, encoded []byte) (identity.Identity, error) {
	var enrolled identity.Identity
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(encoded))
	if err != nil {
		return enrolled, errors.New("REGISTRATION_REQUEST_INVALID")
	}
	request.Header.Set("Content-Type", "application/json")
	response, err := client.Do(request)
	if err != nil {
		return enrolled, config.NetworkFailure(err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK && response.StatusCode != http.StatusCreated {
		return enrolled, errors.New("REGISTRATION_REJECTED")
	}
	responseJSON, err := io.ReadAll(io.LimitReader(response.Body, 4097))
	if err != nil || len(responseJSON) > 4096 || strictjson.Decode(responseJSON, &enrolled) != nil {
		return enrolled, errors.New("REGISTRATION_RESPONSE_INVALID")
	}
	return enrolled, enrolled.Validate()
}
