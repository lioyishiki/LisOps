package protocol

import (
	"crypto/sha256"
	"errors"
)

// Window 保存单条已鉴权连接的序列与有限消息指纹，阻止重放并控制内存占用。
//
// 零值可直接使用；同一窗口的消息应由一个会话循环串行提交。
type Window struct {
	lastSequence uint64
	fingerprints map[string][32]byte
	order        []string
}

// Accept 以连接内序列和最近消息指纹拒绝重放及同 ID 异内容，最多保留一千零二十四条记录。
//
// envelope 必须已通过协议校验，encoded 必须是该信封对应的原始消息字节。
// 成功时推进序列和指纹窗口；重放、标识冲突或序列不合法时返回错误。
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
	// 新连接首帧必须为一，后续只接受递增值；旧 ID 淘汰后仍由序列阻止回放。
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
