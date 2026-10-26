package connection

import (
	"bytes"
	"context"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/identity"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
)

// TestRealWSSHeartbeatProbeCancellationAndCleanup 验证真实 WSS 鉴权、心跳与探测关联，以及取消后无重拨和连接泄漏。
func TestRealWSSHeartbeatProbeCancellationAndCleanup(t *testing.T) {
	enrolled := fixtureIdentity()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	verified := make(chan error, 1)
	var active, attempts atomic.Int32
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
		attempts.Add(1)
		if request.URL.RawQuery != "" || request.Header.Get("Authorization") != "Bearer "+enrolled.Credential || request.Header.Get("X-Lisops-Agent-Id") != enrolled.AgentID {
			http.Error(w, "invalid identity", http.StatusUnauthorized)
			return
		}
		socket, err := websocket.Accept(w, request, nil)
		if err != nil {
			verified <- err
			return
		}
		active.Add(1)
		defer active.Add(-1)
		defer socket.CloseNow()
		if err = serverExchange(ctx, socket, enrolled); err != nil {
			verified <- err
			return
		}
		verified <- nil
		_, _, _ = socket.Read(ctx)
	}))
	defer server.Close()
	caPath := filepath.Join(t.TempDir(), "ca.pem")
	if err := os.WriteFile(caPath, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: server.Certificate().Raw}), 0600); err != nil {
		t.Fatal(err)
	}
	httpClient, err := (config.Config{CAFile: caPath}).HTTPClient()
	if err != nil {
		t.Fatal(err)
	}
	defer httpClient.CloseIdleConnections()
	client := Client{Endpoint: strings.Replace(server.URL, "https:", "wss:", 1) + "/agent/v1/connect", HTTPClient: httpClient, Identity: enrolled, Basic: protocol.BasicInfo{Platform: "windows-amd64", Hostname: "test-host", AgentVersion: "0.4.0", Capabilities: []string{"BASIC_INFO", "HEARTBEAT"}}, Logger: slog.New(slog.NewTextHandler(io.Discard, nil))}
	finished := make(chan error, 1)
	go func() { finished <- client.Run(ctx) }()
	select {
	case err := <-verified:
		if err != nil {
			t.Fatal(err)
		}
	case <-ctx.Done():
		t.Fatal("WSS exchange timed out")
	}
	cancel()
	select {
	case err = <-finished:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("client did not stop promptly")
	}
	deadline := time.Now().Add(time.Second)
	for active.Load() != 0 && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if active.Load() != 0 || attempts.Load() != 1 {
		t.Fatal("socket leaked or redial after cancellation")
	}
}

// TestFragmentedMessageSizeLimit 验证分片重组后的完整消息在上限处可接受，超出一字节即拒绝。
func TestFragmentedMessageSizeLimit(t *testing.T) {
	for _, size := range []int{protocol.MaxFrameBytes, protocol.MaxFrameBytes + 1} {
		t.Run(fmt.Sprint(size), func(t *testing.T) {
			ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
			defer cancel()
			enrolled := fixtureIdentity()
			frame := protocol.Envelope{ProtocolVersion: 1, MessageID: "ready", AgentID: enrolled.AgentID, ConnectionEpoch: 1, Sequence: 1, Type: "CONNECTION_READY", SentAt: time.Now().UTC().Format(time.RFC3339Nano)}
			frame.Payload, _ = json.Marshal(protocol.Ready{HeartbeatSeconds: 10, RecoveryGeneration: enrolled.RecoveryGeneration})
			encoded, _ := json.Marshal(frame)
			encoded = append(encoded, bytes.Repeat([]byte(" "), size-len(encoded))...)
			server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, request *http.Request) {
				socket, err := websocket.Accept(w, request, nil)
				if err != nil {
					return
				}
				defer socket.CloseNow()
				writer, err := socket.Writer(ctx, websocket.MessageText)
				if err != nil {
					return
				}
				if _, err = writer.Write(encoded[:len(encoded)/2]); err != nil {
					return
				}
				if _, err = writer.Write(encoded[len(encoded)/2:]); err != nil {
					return
				}
				if writer.Close() != nil {
					return
				}
				_, _, _ = socket.Read(ctx)
			}))
			defer server.Close()
			socket, _, err := websocket.Dial(ctx, strings.Replace(server.URL, "https:", "wss:", 1), &websocket.DialOptions{HTTPClient: server.Client()})
			if err != nil {
				t.Fatal(err)
			}
			defer socket.CloseNow()
			socket.SetReadLimit(protocol.MaxFrameBytes)
			received := readFrame(ctx, socket)
			if size == protocol.MaxFrameBytes && received.err != nil {
				t.Fatal("boundary fragmented message rejected", received.err)
			}
			if size > protocol.MaxFrameBytes && received.err == nil {
				t.Fatal("oversized fragmented aggregate accepted")
			}
		})
	}
}

// fixtureIdentity 构造格式自洽的测试身份，避免连接测试依赖真实注册服务。
func fixtureIdentity() identity.Identity {
	agentID := "00000000-0000-4000-8000-000000000001"
	generation := strings.Repeat("A", 43)
	return identity.Identity{AgentID: agentID, RecoveryGeneration: generation, Credential: "lisagent1." + generation + "." + agentID + "." + strings.Repeat("B", 43)}
}

// serverExchange 模拟服务端 READY、心跳确认与探测交互，并核对探针返回的序列和关联信息。
func serverExchange(ctx context.Context, socket *websocket.Conn, enrolled identity.Identity) error {
	ready := protocol.Envelope{ProtocolVersion: 1, MessageID: "ready", AgentID: enrolled.AgentID, ConnectionEpoch: 1, Sequence: 1, Type: "CONNECTION_READY", SentAt: time.Now().UTC().Format(time.RFC3339Nano)}
	ready.Payload, _ = json.Marshal(protocol.Ready{HeartbeatSeconds: 10, RecoveryGeneration: enrolled.RecoveryGeneration})
	encoded, _ := json.Marshal(ready)
	if err := socket.Write(ctx, websocket.MessageText, encoded); err != nil {
		return err
	}
	heartbeat := readFrame(ctx, socket)
	if heartbeat.err != nil {
		return heartbeat.err
	}
	if heartbeat.envelope.Type != "HEARTBEAT" || heartbeat.envelope.Sequence != 1 {
		return context.DeadlineExceeded
	}
	ack := ready
	ack.MessageID, ack.Sequence, ack.Type, ack.CorrelationID = "ack", 2, "HEARTBEAT_ACK", &heartbeat.envelope.MessageID
	ack.Payload, _ = json.Marshal(protocol.HeartbeatAck{ReceivedAt: time.Now().UTC().Format(time.RFC3339Nano)})
	encoded, _ = json.Marshal(ack)
	if err := socket.Write(ctx, websocket.MessageText, encoded); err != nil {
		return err
	}
	probe := ready
	probe.MessageID, probe.Sequence, probe.Type, probe.CorrelationID = "probe", 3, "PROBE_REQUEST", nil
	probe.Payload, _ = json.Marshal(protocol.ProbeRequest{Nonce: "nonce-1"})
	encoded, _ = json.Marshal(probe)
	if err := socket.Write(ctx, websocket.MessageText, encoded); err != nil {
		return err
	}
	response := readFrame(ctx, socket)
	if response.err != nil {
		return response.err
	}
	if response.envelope.Type != "PROBE_RESPONSE" || response.envelope.Sequence != 2 || response.envelope.CorrelationID == nil || *response.envelope.CorrelationID != "probe" {
		return context.DeadlineExceeded
	}
	var payload protocol.ProbeResponse
	if err := json.Unmarshal(response.envelope.Payload, &payload); err != nil {
		return err
	}
	if payload.Nonce != "nonce-1" {
		return context.DeadlineExceeded
	}
	return nil
}
