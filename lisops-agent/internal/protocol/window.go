package protocol

import (
	"crypto/sha256"
	"errors"
)

// Window is scoped to one authenticated connection and bounds retained IDs.
type Window struct {
	lastSequence uint64
	fingerprints map[string][32]byte
	order        []string
}

func (window *Window) Accept(envelope Envelope, encoded []byte) error {
	if window.fingerprints == nil {
		window.fingerprints = make(map[string][32]byte)
	}
	fingerprint := sha256.Sum256(encoded)
	if previous, exists := window.fingerprints[envelope.MessageID]; exists {
		if previous != fingerprint {
			return errors.New("MESSAGE_ID_CONFLICT")
		}
		return errors.New("DUPLICATE_MESSAGE")
	}
	if envelope.Sequence <= window.lastSequence || window.lastSequence == 0 && envelope.Sequence != 1 {
		return errors.New("INVALID_SEQUENCE")
	}
	window.lastSequence = envelope.Sequence
	window.fingerprints[envelope.MessageID] = fingerprint
	window.order = append(window.order, envelope.MessageID)
	if len(window.order) > 1024 {
		delete(window.fingerprints, window.order[0])
		window.order = window.order[1:]
	}
	return nil
}
