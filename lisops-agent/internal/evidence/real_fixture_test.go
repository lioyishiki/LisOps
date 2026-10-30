package evidence

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
)

// TestCaptureRealReadOnlyEvidenceFixture 记录真实 OS/自定义日志及哈希，明确它未经过 Java/MinIO 链路。
func TestCaptureRealReadOnlyEvidenceFixture(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	loadDone := make(chan struct{})
	loadStopped := make(chan struct{})
	go fixtureCPULoad(loadDone, loadStopped)
	defer func() { close(loadDone); <-loadStopped }()
	processEnvelope, binding := testRequest(t, "PROCESS_SNAPSHOT")
	dispatcher := Dispatcher{}
	process := dispatcher.Collect(ctx, processEnvelope, binding)
	if process.Status != "AVAILABLE" {
		t.Fatal("real OS fixture unavailable", process.Reason)
	}
	assertFixtureProcess(t, process)
	logRequest := testLogRequest(time.Now().UTC())
	directory := t.TempDir()
	stamp := time.Now().Add(-time.Minute).UTC().Format(time.RFC3339Nano)
	if err := os.WriteFile(filepath.Join(directory, "custom.log"), []byte(stamp+" event=fixture password=fixture-redaction-sentinel\n"), 0600); err != nil {
		t.Fatal(err)
	}
	dispatcher.Sources = []config.LogSource{{SourceID: "custom", Directory: directory, File: "custom.log"}}
	var authorized Request
	_ = json.Unmarshal(processEnvelope.Payload, &authorized)
	authorized.EvidenceType = "LOG_WINDOW"
	authorized.Parameters = logRequest.Parameters
	authorized.CorrelationID = "00000000-0000-4000-8000-000000000002"
	logEnvelope := processEnvelope
	logEnvelope.MessageID = authorized.CorrelationID
	logEnvelope.Payload, _ = json.Marshal(authorized)
	log := dispatcher.Collect(ctx, logEnvelope, binding)
	if log.Status != "AVAILABLE" {
		t.Fatal("real custom log unavailable", log.Reason)
	}
	artifact := map[string]any{"sourceKind": "REAL_OS_FIXTURE", "chain": "OS_AND_DISPATCHER_ONLY", "authorizationContext": "SYNTHETIC_LOCAL_BINDING", "fixtureProcessPid": os.Getpid(), "capturedAt": time.Now().UTC().Format(time.RFC3339Nano), "process": hashedFixture(t, process), "log": hashedFixture(t, log)}
	encoded, err := json.Marshal(artifact)
	if err != nil {
		t.Fatal(err)
	}
	t.Log("READ_ONLY_FIXTURE_JSON=" + string(encoded))
}

// assertFixtureProcess 要求当前真实受控负载存在且具有正 CPU，不能只凭 AVAILABLE 状态生成来源证据。
func assertFixtureProcess(t *testing.T, response Response) {
	t.Helper()
	snapshot := response.Content.(ProcessSnapshot)
	for _, entry := range snapshot.Processes {
		if entry.PID == os.Getpid() && entry.CPUPercent != nil && *entry.CPUPercent > 0 && entry.RSSBytes != nil {
			return
		}
	}
	t.Fatal("real controlled process CPU/RSS missing")
}

var fixtureCPUSink atomic.Uint64

// fixtureCPULoad 只在当前测试进程的 goroutine 产生受控负载，采集器自身不执行命令或派生进程。
func fixtureCPULoad(done <-chan struct{}, stopped chan<- struct{}) {
	defer close(stopped)
	for {
		select {
		case <-done:
			return
		default:
			value := fixtureCPUSink.Load()
			for cycle := 0; cycle < 10000; cycle++ {
				value = value*1664525 + 1013904223
			}
			fixtureCPUSink.Store(value)
		}
	}
}

// hashedFixture 将采集结果的实际序列化字节与 SHA256 一起提供给来源复核。
func hashedFixture(t *testing.T, response Response) map[string]any {
	t.Helper()
	encoded, err := json.Marshal(response)
	if err != nil {
		t.Fatal(err)
	}
	digest := sha256.Sum256(encoded)
	return map[string]any{"payload": json.RawMessage(encoded), "sha256": hex.EncodeToString(digest[:])}
}
