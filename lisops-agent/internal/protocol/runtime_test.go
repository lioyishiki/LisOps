package protocol

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// heartbeatFixture 提供包含最大安全连接代次的合法心跳，用于协议边界测试。
func heartbeatFixture() []byte {
	return []byte(`{"protocolVersion":1,"messageId":"message-1","agentId":"240000000000000001","connectionEpoch":9007199254740991,"sequence":1,"correlationId":null,"type":"HEARTBEAT","sentAt":"2026-10-26T01:02:03Z","payload":{"platform":"windows-amd64","hostname":"host","agentVersion":"0.4.0","capabilities":["BASIC_INFO","HEARTBEAT"]}}`)
}

// TestEntityIDCanonicalPositiveInt64 验证字符串精度边界和所有非规范十进制表示被明确拒绝。
func TestEntityIDCanonicalPositiveInt64(t *testing.T) {
	for _, valid := range []string{"1", "9007199254740991", "9007199254740993", "9223372036854775807"} {
		if !ValidEntityID(valid) {
			t.Fatalf("canonical entity identity rejected: %s", valid)
		}
	}
	for _, invalid := range []string{"", "0", "-1", "+1", "01", "1.0", "1e3", " 1", "1 ", "1\n", "１", "9223372036854775808", "00000000-0000-4000-8000-000000000001"} {
		if ValidEntityID(invalid) {
			t.Fatalf("noncanonical entity identity accepted: %q", invalid)
		}
		malformed := strings.Replace(string(heartbeatFixture()), `"agentId":"240000000000000001"`, `"agentId":`+stringJSON(invalid), 1)
		if _, err := Decode([]byte(malformed)); err == nil {
			t.Fatalf("noncanonical envelope entity accepted: %q", invalid)
		}
	}
}

// stringJSON 通过标准编码器构造边界负例，保留换行等字符的真实 JSON 语义。
func stringJSON(candidate string) string {
	encoded, _ := json.Marshal(candidate)
	return string(encoded)
}

// TestEnvelopeRequiredFieldsAndIntegerBoundaries 验证信封字段、整数、类型、时间、能力和严格 JSON 的拒绝边界。
func TestEnvelopeRequiredFieldsAndIntegerBoundaries(t *testing.T) {
	fixture := heartbeatFixture()
	if _, err := Decode(fixture); err != nil {
		t.Fatal(err)
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(fixture, &fields); err != nil {
		t.Fatal(err)
	}
	for name := range fields {
		t.Run("missing-"+name, func(t *testing.T) {
			var missing map[string]json.RawMessage
			json.Unmarshal(fixture, &missing)
			delete(missing, name)
			encoded, _ := json.Marshal(missing)
			if _, err := Decode(encoded); err == nil {
				t.Fatal("missing required field accepted")
			}
		})
	}
	for _, malformed := range []string{
		strings.Replace(string(fixture), `9007199254740991`, `9007199254740992`, 1),
		strings.Replace(string(fixture), `"sequence":1`, `"sequence":0`, 1),
		strings.Replace(string(fixture), `"sequence":1`, `"sequence":1.1`, 1),
		strings.Replace(string(fixture), `"sequence":1`, `"sequence":"1"`, 1),
		strings.Replace(string(fixture), `"protocolVersion":1`, `"protocolVersion":999`, 1),
		strings.Replace(string(fixture), `"type":"HEARTBEAT"`, `"type":"EXECUTE"`, 1),
		strings.Replace(string(fixture), `"sequence":1`, `"sequence":1,"sequence":2`, 1),
		strings.Replace(string(fixture), `"hostname":"host"`, `"hostname":"host","hostname":"other"`, 1),
		strings.Replace(string(fixture), `01:02:03Z`, `01:02:03`, 1),
		strings.Replace(string(fixture), `01:02:03Z`, `01:02:03,1Z`, 1),
		strings.Replace(string(fixture), `01:02:03Z`, `01:02:03.1234567890Z`, 1),
		strings.Replace(string(fixture), `"correlationId":null`, `"correlationId":12`, 1),
		strings.Replace(string(fixture), `"payload":{`, `"unknown":true,"payload":{`, 1),
		strings.Replace(string(fixture), `"capabilities":["BASIC_INFO","HEARTBEAT"]`, `"capabilities":["HEARTBEAT","HEARTBEAT"]`, 1),
		strings.Replace(string(fixture), `"hostname":"host"`, `"Hostname":"host"`, 1),
		strings.Replace(string(fixture), `"protocolVersion":1`, `"ProtocolVersion":1`, 1),
	} {
		if _, err := Decode([]byte(malformed)); err == nil {
			t.Fatalf("invalid envelope accepted: %s", malformed)
		}
	}
}

// TestSharedProtocolFixtures 验证所有登记消息类型各有共享样例且可按同一契约解码。
func TestSharedProtocolFixtures(t *testing.T) {
	paths, err := filepath.Glob("../../../contracts/agent/fixtures/*.json")
	if err != nil || len(paths) != len(payloadValidators) {
		t.Fatal("one shared fixture per registered message required", err)
	}
	seen := make(map[string]bool)
	for _, path := range paths {
		encoded, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		envelope, err := Decode(encoded)
		if err != nil {
			t.Fatalf("fixture %s: %s", filepath.Base(path), err)
		}
		if seen[envelope.Type] {
			t.Fatal("duplicate message fixture", envelope.Type)
		}
		seen[envelope.Type] = true
	}
}

// TestFrameSizeBoundary 验证完整消息大小上限可接受，超过一字节即拒绝。
func TestFrameSizeBoundary(t *testing.T) {
	fixture := heartbeatFixture()
	boundary := append(fixture, bytes.Repeat([]byte(" "), MaxFrameBytes-len(fixture))...)
	if _, err := Decode(boundary); err != nil {
		t.Fatal(err)
	}
	if _, err := Decode(append(boundary, ' ')); err == nil {
		t.Fatal("frame larger than limit accepted")
	}
}

// TestWindowDetectsReplayAndRetainsBoundedIDs 验证重放和同 ID 异内容拒绝、缓存有界，以及新连接从序列一开始。
func TestWindowDetectsReplayAndRetainsBoundedIDs(t *testing.T) {
	var window Window
	envelope, _ := Decode(heartbeatFixture())
	if err := window.Accept(envelope, heartbeatFixture()); err != nil {
		t.Fatal(err)
	}
	for range 3 {
		if err := window.Accept(envelope, heartbeatFixture()); err == nil {
			t.Fatal("replay accepted")
		}
	}
	if err := window.Accept(envelope, []byte("changed")); err == nil || err.Error() != "MESSAGE_ID_CONFLICT" {
		t.Fatal("same-ID conflict not identified")
	}
	for sequence := uint64(2); sequence <= 1100; sequence++ {
		envelope.Sequence = sequence
		envelope.MessageID, _ = NewMessageID()
		if err := window.Accept(envelope, []byte(envelope.MessageID)); err != nil {
			t.Fatal(err)
		}
	}
	if len(window.fingerprints) != 1024 || len(window.order) != 1024 {
		t.Fatal("deduplication memory not bounded")
	}
	envelope.Sequence = 1
	envelope.MessageID = "new-epoch"
	var newWindow Window
	if err := newWindow.Accept(envelope, []byte("new")); err != nil {
		t.Fatal("new connection must restart at sequence1", err)
	}
}
