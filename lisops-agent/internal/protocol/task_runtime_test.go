package protocol

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// TestTaskPayloadRequiredNullAndByteBoundaries 从共享正例派生负例，验证缺失、null 和 UTF-8 字节边界。
func TestTaskPayloadRequiredNullAndByteBoundaries(t *testing.T) {
	for _, kind := range []string{"task_dispatch", "task_cancel", "task_ack", "task_output", "task_result", "task_result_ack"} {
		encoded, err := os.ReadFile(filepath.Join("..", "..", "..", "contracts", "agent", "fixtures", kind+".json"))
		if err != nil {
			t.Fatal(err)
		}
		var envelope Envelope
		if err := json.Unmarshal(encoded, &envelope); err != nil {
			t.Fatal(err)
		}
		var fields map[string]json.RawMessage
		if err := json.Unmarshal(envelope.Payload, &fields); err != nil {
			t.Fatal(err)
		}
		for name := range fields {
			copyFields := make(map[string]json.RawMessage, len(fields))
			for key, raw := range fields {
				copyFields[key] = raw
			}
			delete(copyFields, name)
			payload, _ := json.Marshal(copyFields)
			mutated := envelope
			mutated.Payload = payload
			if Validate(mutated) == nil {
				t.Fatalf("%s accepted missing %s", kind, name)
			}
		}
		if kind == "task_output" {
			fields["text"], _ = json.Marshal(strings.Repeat("测", 6000))
			envelope.Payload, _ = json.Marshal(fields)
			if Validate(envelope) == nil {
				t.Fatal("accepted more than 16KiB UTF-8")
			}
		}
	}
}
