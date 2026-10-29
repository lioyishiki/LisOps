package evidence

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
)

// TestProcessCPUAndIdentityReuse 验证四核半秒归一化、真实零和 PID 复用不足样本。
func TestProcessCPUAndIdentityReuse(t *testing.T) {
	percent := ProcessCPU(1, 1.5, 500*time.Millisecond, 4)
	if percent == nil || *percent != 25 {
		t.Fatal("CPU normalization must be 25%")
	}
	zero := ProcessCPU(1, 1, 500*time.Millisecond, 4)
	if zero == nil || *zero != 0 {
		t.Fatal("valid zero increment must remain numeric zero")
	}
	if ProcessCPU(2, 1, time.Second, 4) != nil || ProcessCPU(1, 2, 0, 4) != nil {
		t.Fatal("invalid counters became CPU")
	}
	first := map[int]processCounter{1: {process: Process{PID: 1, Name: "old", Status: "R"}, identity: "start-a", readable: true, cpuSeconds: 1}, 2: {process: Process{PID: 2, Name: "exiting", Status: "R"}, identity: "start-b", readable: true}}
	second := map[int]processCounter{1: {process: Process{PID: 1, Name: "new", Status: "R"}, identity: "start-new", readable: true, cpuSeconds: 2}, 3: {process: Process{PID: 3, Name: "created", Status: "R"}, identity: "start-c", readable: true, cpuSeconds: 1}}
	snapshot, truncated, insufficient := normalizeProcesses(first, second, 100, time.Second)
	if truncated || !insufficient || len(snapshot.Processes) != 3 {
		t.Fatal("process lifecycle metadata missing")
	}
	for _, entry := range snapshot.Processes {
		if entry.CPUPercent != nil {
			t.Fatal("single/PID reuse sample became zero")
		}
	}
}

// TestProcessLimitSortingAndNames 验证一百进程边界、CPU 降序和 UTF-8 名称字节限额。
func TestProcessLimitSortingAndNames(t *testing.T) {
	first, second := make(map[int]processCounter), make(map[int]processCounter)
	for pid := 1; pid <= 101; pid++ {
		first[pid] = processCounter{process: Process{PID: pid}, identity: "same", readable: true}
		second[pid] = processCounter{process: Process{PID: pid, Name: strings.Repeat("进", 100)}, identity: "same", readable: true, cpuSeconds: float64(pid) / 10000}
	}
	snapshot, truncated, _ := normalizeProcesses(first, second, 100, time.Second)
	if !truncated || len(snapshot.Processes) != 100 || snapshot.Processes[0].PID != 101 {
		t.Fatal("process limit/sorting failed")
	}
	if len(snapshot.Processes[0].Name) > 128 {
		t.Fatal("process name exceeded byte budget")
	}
}

// TestEvidenceSecondAuthorizationAndQuotas 验证当前绑定、旧代次、无关 null 字段和每分钟限额。
func TestEvidenceSecondAuthorizationAndQuotas(t *testing.T) {
	envelope, binding := testRequest(t, "PROCESS_SNAPSHOT")
	if _, err := decodeRequest(envelope, binding, time.Now()); err != nil {
		t.Fatal(err)
	}
	for _, mutation := range []func(*Request){func(request *Request) { request.HostID = "host-2" }, func(request *Request) { request.ConnectionEpoch = 2 }, func(request *Request) { request.Authorization.Action = "execute" }, func(request *Request) { request.Authorization.RecoveryGeneration = "old" }, func(request *Request) { request.Deadline = time.Now().Add(-time.Second).UTC().Format(time.RFC3339Nano) }, func(request *Request) { window := 249; request.Parameters.SampleWindowMs = &window }} {
		copyEnvelope, _ := testRequest(t, "PROCESS_SNAPSHOT")
		var request Request
		_ = json.Unmarshal(copyEnvelope.Payload, &request)
		mutation(&request)
		copyEnvelope.Payload, _ = json.Marshal(request)
		if _, err := decodeRequest(copyEnvelope, binding, time.Now()); err == nil {
			t.Fatal("invalid evidence request accepted")
		}
	}
	bad := envelope
	bad.Payload = []byte(strings.Replace(string(envelope.Payload), `"limit":100`, `"limit":100,"sourceId":null`, 1))
	if _, err := decodeRequest(bad, binding, time.Now()); err == nil {
		t.Fatal("irrelevant null option accepted")
	}
	dispatcher := Dispatcher{}
	now := time.Now()
	for attempt := 0; attempt < 6; attempt++ {
		if !dispatcher.reserve("240000000000000003", now) {
			t.Fatal("valid quota denied")
		}
		if dispatcher.reserve("user-2", now) {
			t.Fatal("parallel host collection accepted")
		}
		dispatcher.release()
	}
	if dispatcher.reserve("240000000000000003", now) {
		t.Fatal("seventh minute request accepted")
	}
	if !dispatcher.reserve("240000000000000003", now.Add(time.Minute)) {
		t.Fatal("half-open minute did not reset")
	}
	dispatcher.release()
}

// TestEvidencePermissionVersionBoundary 验证初始版本零有效，缺失、null 和超安全整数均拒绝。
func TestEvidencePermissionVersionBoundary(t *testing.T) {
	for _, test := range []struct {
		replacement string
		accepted    bool
	}{{`"permissionVersion":0`, true}, {`"permissionVersion":9007199254740991`, true}, {`"permissionVersion":9007199254740992`, false}, {`"permissionVersion":null`, false}, {`"removedVersion":0`, false}} {
		envelope, binding := testRequest(t, "PROCESS_SNAPSHOT")
		envelope.Payload = []byte(strings.Replace(string(envelope.Payload), `"permissionVersion":1`, test.replacement, 1))
		_, err := decodeRequest(envelope, binding, time.Now())
		if (err == nil) != test.accepted {
			t.Fatalf("permission version boundary %s: %v", test.replacement, err)
		}
	}
}

// TestQuotedSecretKeys 验证 JSON 和单引号日志字段的秘密不能绕过脱敏。
func TestQuotedSecretKeys(t *testing.T) {
	for _, line := range []string{`{"password":"sentinel-one","token":"sentinel-two"}`, `{'api_key':'sentinel-three'}`, `{"Authorization":"Bearer sentinel-four"}`, `"Cookie": "sentinel-five"`, `connection_string="sentinel-six"`} {
		redactor := logRedactor{}
		redacted, err := redactor.redact(line)
		if err != nil || strings.Contains(redacted, "sentinel") {
			t.Fatalf("quoted key leaked: %s %v", redacted, err)
		}
	}
}

// TestApprovedLogWindowRedactionAndLimit 验证固定文件窗口、敏感内容移除和行/字节截断。
func TestApprovedLogWindowRedactionAndLimit(t *testing.T) {
	directory := t.TempDir()
	path := filepath.Join(directory, "custom.log")
	now := time.Now().UTC()
	stamp := now.Add(-time.Minute).Format(time.RFC3339Nano)
	text := stamp + " password=redaction-sentinel-one token=redaction-sentinel-two Authorization: Bearer redaction-sentinel-three\n" + stamp + " postgres://fixture:sentinel-four@example.invalid/db\n" + "timestamp-unparseable sentinel-five\n"
	if err := os.WriteFile(path, []byte(text), 0600); err != nil {
		t.Fatal(err)
	}
	request := testLogRequest(now)
	file, cleanup, err := openLogSource(config.LogSource{SourceID: "custom", Directory: directory, File: "custom.log"})
	if err != nil {
		t.Fatal(err)
	}
	defer cleanup()
	excerpt, truncated, err := readLogWindow(context.Background(), file, request)
	if err != nil || truncated || len(excerpt.Lines) != 2 || excerpt.UnparseableLines != 1 {
		t.Fatal("log window result incorrect", err)
	}
	encoded, _ := json.Marshal(excerpt)
	for _, secret := range []string{"sentinel-one", "sentinel-two", "sentinel-three", "sentinel-four", "sentinel-five"} {
		if strings.Contains(string(encoded), secret) {
			t.Fatal("raw log secret escaped redaction")
		}
	}
	redactor := logRedactor{}
	for _, line := range []string{strings.Join([]string{"-----BEGIN", "PRIVATE", "KEY-----"}, " "), "sentinel-private-value", strings.Join([]string{"-----END", "PRIVATE", "KEY-----"}, " ")} {
		redacted, err := redactor.redact(line)
		if err != nil || strings.Contains(redacted, "sentinel") {
			t.Fatal("multiline private secret escaped")
		}
	}
}

// TestUnsafeLogPathsAndHardLinks 验证穿越、未登记文件和硬链接均不能通过安全打开。
func TestUnsafeLogPathsAndHardLinks(t *testing.T) {
	directory := t.TempDir()
	path := filepath.Join(directory, "custom.log")
	if err := os.WriteFile(path, []byte("fixture"), 0600); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"../custom.log", "/custom.log", "a/custom.log", "custom.log:stream"} {
		if file, cleanup, err := openLogSource(config.LogSource{Directory: directory, File: name}); err == nil {
			cleanup()
			file.Close()
			t.Fatal("unsafe file path accepted")
		}
	}
	link := filepath.Join(directory, "hard.log")
	if err := os.Link(path, link); err != nil {
		t.Fatal(err)
	}
	if file, cleanup, err := openLogSource(config.LogSource{Directory: directory, File: "custom.log"}); err == nil {
		cleanup()
		file.Close()
		t.Fatal("hard linked file accepted")
	}
	if runtime.GOOS == "linux" {
		if err := os.Remove(link); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink(path, link); err != nil {
			t.Fatal(err)
		}
		if file, cleanup, err := openLogSource(config.LogSource{Directory: directory, File: "hard.log"}); err == nil {
			cleanup()
			file.Close()
			t.Fatal("symbolic link accepted")
		}
	}
}

// TestLogLimitsAndMissingTimestamp 验证二百行、六十四 KiB 和无效时间均不越界外发。
func TestLogLimitsAndMissingTimestamp(t *testing.T) {
	now := time.Now().UTC()
	request := testLogRequest(now)
	stamp := now.Add(-time.Minute).Format(time.RFC3339Nano)
	for _, content := range []string{strings.Repeat(stamp+" visible\n", 201), strings.Repeat(stamp+" "+strings.Repeat("x", 1000)+"\n", 100)} {
		path := filepath.Join(t.TempDir(), "custom.log")
		if err := os.WriteFile(path, []byte(content), 0600); err != nil {
			t.Fatal(err)
		}
		file, err := os.Open(path)
		if err != nil {
			t.Fatal(err)
		}
		excerpt, truncated, err := readLogWindow(context.Background(), file, request)
		file.Close()
		encoded, _ := json.Marshal(excerpt)
		if err != nil || !truncated || len(excerpt.Lines) > 200 || len(encoded) > 65536 {
			t.Fatal("log bound violated", err)
		}
	}
}

// TestRealReadOnlyProcessSnapshot 短时自检当前 OS 只读来源，不执行或启动任何进程。
func TestRealReadOnlyProcessSnapshot(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	counters, _, err := readProcesses(ctx)
	if err != nil {
		t.Fatal(err)
	}
	current, exists := counters[os.Getpid()]
	if !exists || current.process.StartedAt == nil || current.process.Name == "" {
		t.Fatal("current process source unavailable")
	}
	encoded, _ := json.Marshal(current.process)
	if strings.Contains(string(encoded), "cmdline") || strings.Contains(string(encoded), "environ") || strings.Contains(string(encoded), "cwd") {
		t.Fatal("unapproved process field returned")
	}
}

// testRequest 构造与当前本地绑定一致的合成请求，不充当真实授权证据。
func testRequest(t *testing.T, evidenceType string) (protocol.Envelope, Binding) {
	t.Helper()
	binding := Binding{HostID: "240000000000000171", AgentID: "240000000000000001", RecoveryGeneration: strings.Repeat("A", 43), Epoch: 1}
	request := Request{HostID: binding.HostID, AgentID: binding.AgentID, ConnectionEpoch: 1, CorrelationID: "00000000-0000-4000-8000-000000000001", EvidenceType: evidenceType, Deadline: time.Now().Add(5 * time.Second).UTC().Format(time.RFC3339Nano), Authorization: Authorization{UserID: "240000000000000003", HostID: binding.HostID, Action: "evidence:read", RecoveryGeneration: binding.RecoveryGeneration, PermissionVersion: 1, PolicyVersion: "evidence-v1"}, Parameters: Parameters{Limit: 100}}
	payload, err := json.Marshal(request)
	if err != nil {
		t.Fatal(err)
	}
	return protocol.Envelope{Type: "EVIDENCE_REQUEST", MessageID: request.CorrelationID, AgentID: binding.AgentID, ConnectionEpoch: 1, Payload: payload}, binding
}

// testLogRequest 固定十五分钟以内的半开日志窗口和批准 sourceId。
func testLogRequest(now time.Time) Request {
	start, end, source := now.Add(-5*time.Minute).Format(time.RFC3339Nano), now.Format(time.RFC3339Nano), "custom"
	return Request{EvidenceType: "LOG_WINDOW", Parameters: Parameters{Limit: 200, SourceID: &source, Start: &start, End: &end}}
}
