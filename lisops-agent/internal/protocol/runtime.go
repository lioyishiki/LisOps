package protocol

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"regexp"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

const MaxFrameBytes = 262144
const MaxSafeInteger uint64 = 9007199254740991

var identifier = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$`)
var generation = regexp.MustCompile(`^[A-Za-z0-9_-]{43}$`)
var nonce = regexp.MustCompile(`^[A-Za-z0-9._:-]{1,128}$`)
var capabilityName = regexp.MustCompile(`^[A-Z][A-Z0-9_]{0,63}$`)
var timestampPattern = regexp.MustCompile(`^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,9})?Z$`)
var payloadValidators = map[string]func(Envelope) error{
	"CONNECTION_READY": validateReady,
	"HEARTBEAT":        validateHeartbeat,
	"HEARTBEAT_ACK":    validateAck,
	"PROBE_REQUEST":    validateProbeRequest,
	"PROBE_RESPONSE":   validateProbeResponse,
}

type Ready struct {
	HeartbeatSeconds   uint64 `json:"heartbeatSeconds"`
	RecoveryGeneration string `json:"recoveryGeneration"`
}

type BasicInfo struct {
	Platform     string   `json:"platform"`
	Hostname     string   `json:"hostname"`
	AgentVersion string   `json:"agentVersion"`
	Capabilities []string `json:"capabilities"`
}

type ProbeRequest struct {
	Nonce string `json:"nonce"`
}

type ProbeResponse struct {
	BasicInfo
	Nonce string `json:"nonce"`
}

type HeartbeatAck struct {
	ReceivedAt string `json:"receivedAt"`
}

func Decode(encoded []byte) (Envelope, error) {
	var envelope Envelope
	if len(encoded) > MaxFrameBytes {
		return envelope, errors.New("FRAME_TOO_LARGE")
	}
	if err := strictjson.Decode(encoded, &envelope); err != nil {
		return envelope, errors.New("INVALID_JSON")
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(encoded, &fields); err != nil || len(fields) != 9 {
		return envelope, errors.New("INVALID_ENVELOPE")
	}
	for name, field := range fields {
		if name != "correlationId" && string(field) == "null" {
			return envelope, errors.New("INVALID_ENVELOPE")
		}
	}
	return envelope, Validate(envelope)
}

func Validate(envelope Envelope) error {
	if envelope.ProtocolVersion != Version || !ValidID(envelope.MessageID) || !ValidID(envelope.AgentID) {
		return errors.New("INVALID_ENVELOPE")
	}
	if !safePositive(envelope.ConnectionEpoch) || !safePositive(envelope.Sequence) || !ValidUTC(envelope.SentAt) {
		return errors.New("INVALID_ENVELOPE")
	}
	if envelope.CorrelationID != nil && !ValidID(*envelope.CorrelationID) {
		return errors.New("INVALID_CORRELATION")
	}
	return validatePayload(envelope)
}

func ValidID(candidate string) bool { return identifier.MatchString(candidate) }

func ValidUTC(candidate string) bool {
	_, err := time.Parse(time.RFC3339Nano, candidate)
	return err == nil && timestampPattern.MatchString(candidate)
}

func NewMessageID() (string, error) {
	var entropy [16]byte
	if _, err := rand.Read(entropy[:]); err != nil {
		return "", err
	}
	return hex.EncodeToString(entropy[:]), nil
}

func safePositive(integer uint64) bool { return integer > 0 && integer <= MaxSafeInteger }

func validatePayload(envelope Envelope) error {
	validator, supported := payloadValidators[envelope.Type]
	if !supported {
		return errors.New("UNSUPPORTED_MESSAGE")
	}
	return validator(envelope)
}

func validateReady(envelope Envelope) error {
	var ready Ready
	if err := strictjson.Decode(envelope.Payload, &ready); err != nil || ready.HeartbeatSeconds != 10 || !ValidGeneration(ready.RecoveryGeneration) || envelope.CorrelationID != nil {
		return errors.New("INVALID_READY")
	}
	return nil
}

func validateHeartbeat(envelope Envelope) error {
	var basic BasicInfo
	if err := strictjson.Decode(envelope.Payload, &basic); err != nil || !validBasic(basic) || envelope.CorrelationID != nil {
		return errors.New("INVALID_HEARTBEAT")
	}
	return nil
}

func validateAck(envelope Envelope) error {
	var ack HeartbeatAck
	if err := strictjson.Decode(envelope.Payload, &ack); err != nil || !ValidUTC(ack.ReceivedAt) || envelope.CorrelationID == nil {
		return errors.New("INVALID_ACK")
	}
	return nil
}

func validateProbeRequest(envelope Envelope) error {
	var probe ProbeRequest
	if err := strictjson.Decode(envelope.Payload, &probe); err != nil || !nonce.MatchString(probe.Nonce) || envelope.CorrelationID != nil {
		return errors.New("INVALID_PROBE")
	}
	return nil
}

func validateProbeResponse(envelope Envelope) error {
	var probe ProbeResponse
	if err := strictjson.Decode(envelope.Payload, &probe); err != nil || !validBasic(probe.BasicInfo) || !effectiveCapabilities(probe.Capabilities) || !nonce.MatchString(probe.Nonce) || envelope.CorrelationID == nil {
		return errors.New("INVALID_PROBE")
	}
	return nil
}

func validBasic(basic BasicInfo) bool {
	if basic.Platform != "linux-amd64" && basic.Platform != "windows-amd64" {
		return false
	}
	if !safeText(basic.Hostname, 253) || !safeText(basic.AgentVersion, 64) || len(basic.Capabilities) > 64 || basic.Capabilities == nil {
		return false
	}
	seen := make(map[string]bool)
	for _, capability := range basic.Capabilities {
		if !capabilityName.MatchString(capability) || seen[capability] {
			return false
		}
		seen[capability] = true
	}
	return true
}

func ValidGeneration(candidate string) bool { return generation.MatchString(candidate) }

func effectiveCapabilities(capabilities []string) bool {
	if len(capabilities) > 2 {
		return false
	}
	for _, capability := range capabilities {
		if capability != "BASIC_INFO" && capability != "HEARTBEAT" {
			return false
		}
	}
	return true
}

func safeText(candidate string, maximum int) bool {
	if strings.TrimSpace(candidate) == "" || utf8.RuneCountInString(candidate) > maximum {
		return false
	}
	for _, character := range candidate {
		if unicode.IsControl(character) {
			return false
		}
	}
	return true
}
