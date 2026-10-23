package protocol

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"os"
	"reflect"
	"testing"
)

func TestGeneratedEnvelopeMatchesSchema(t *testing.T) {
	schemaBytes, err := os.ReadFile("../../../contracts/agent/envelope-v1.schema.json")
	if err != nil {
		t.Fatal(err)
	}
	schemaHash := sha256.Sum256(bytes.ReplaceAll(schemaBytes, []byte("\r\n"), []byte("\n")))
	if hex.EncodeToString(schemaHash[:]) != SchemaSHA256 {
		t.Fatal("generated model does not match the shared schema")
	}
	var schema struct {
		Properties map[string]json.RawMessage `json:"properties"`
	}
	if err := json.Unmarshal(schemaBytes, &schema); err != nil {
		t.Fatal(err)
	}
	envelopeType := reflect.TypeOf(Envelope{})
	if envelopeType.NumField() != len(schema.Properties) {
		t.Fatal("generated envelope field count differs from schema")
	}
	for index := range envelopeType.NumField() {
		jsonName := envelopeType.Field(index).Tag.Get("json")
		if _, exists := schema.Properties[jsonName]; !exists {
			t.Fatalf("unexpected generated envelope field %s", jsonName)
		}
	}
}

func TestEnvelopeRetainsSafeIntegerBoundary(t *testing.T) {
	var envelope Envelope
	if err := json.Unmarshal([]byte(`{"connectionEpoch":9007199254740991,"sequence":9007199254740991}`), &envelope); err != nil {
		t.Fatal(err)
	}
	if envelope.ConnectionEpoch != 9007199254740991 || envelope.Sequence != 9007199254740991 {
		t.Fatal("integer identity was rounded")
	}
}
