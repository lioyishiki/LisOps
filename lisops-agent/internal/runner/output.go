package runner

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"sync"
	"unicode/utf8"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/redaction"
)

// OutputLimit 是 stdout 和 stderr 共享的持久明文预算，而非每条流各自的上限。
const OutputLimit = 1048576
const chunkLimit = 16384
const lineLimit = 65536

// Chunk 按合并顺序保留来源，便于跨连接重放而不重复保存输出。
type Chunk struct {
	Index  int    `json:"index"`
	Stream string `json:"stream"`
	Text   string `json:"text"`
}

// Output 保存已脱敏且有界的输出，接收总量包含被丢弃的输入字节。
type Output struct {
	Chunks    []Chunk `json:"chunks"`
	Bytes     int     `json:"bytes"`
	Received  int64   `json:"received"`
	Truncated bool    `json:"truncated"`
	Hash      string  `json:"hash"`
}

// outputCapture 同步两条 os/exec 复制协程，仅在持久化前保留脱敏文本。
type outputCapture struct {
	lock   sync.Mutex
	output Output
}

// streamWriter 跨写入保留一行；超长行整行隐藏，防止秘密跨 chunk 泄露或无界缓存。
type streamWriter struct {
	capture  *outputCapture
	stream   string
	pending  []byte
	dropping bool
	redactor redaction.LineRedactor
}

// Write 始终消费输入；预算耗尽后继续排空管道，不能让子进程因输出阻塞。
func (writer *streamWriter) Write(encoded []byte) (int, error) {
	writer.capture.lock.Lock()
	defer writer.capture.lock.Unlock()
	writer.capture.output.Received += int64(len(encoded))
	for _, character := range encoded {
		writer.consumeByte(character)
	}
	return len(encoded), nil
}

// consumeByte 仅允许完整行进入脱敏器，断在任意字节位置的秘密都不会提前写出。
func (writer *streamWriter) consumeByte(character byte) {
	if character == '\n' {
		writer.flushLine("\n")
		return
	}
	if writer.dropping {
		return
	}
	if len(writer.pending) == lineLimit {
		writer.pending = nil
		writer.dropping = true
		writer.capture.output.Truncated = true
		return
	}
	writer.pending = append(writer.pending, character)
}

// flushLine 对二进制或超长行采取整行隐藏，不允许错误时回退原文。
func (writer *streamWriter) flushLine(suffix string) {
	line := "[REDACTED_OVERSIZED_LINE]"
	if !writer.dropping {
		var err error
		if !utf8.Valid(writer.pending) {
			writer.dropping = true
		}
		line, err = writer.redactor.Redact(string(writer.pending))
		if err != nil {
			line = "[REDACTED_BINARY_OUTPUT]"
			writer.dropping = true
			writer.capture.output.Truncated = true
		}
		if writer.dropping {
			line = "[REDACTED_BINARY_OUTPUT]"
			writer.capture.output.Truncated = true
		}
	}
	writer.capture.append(writer.stream, line+suffix)
	writer.pending = writer.pending[:0]
	// 来源已不透明时继续隐藏其后内容，避免超长私钥起始行使后续私钥正文泄露。
}

// finish 在复制协程已结束后处理末尾无换行文本，避免截断一个秘密后直接保存。
func (writer *streamWriter) finish() {
	writer.capture.lock.Lock()
	defer writer.capture.lock.Unlock()
	if len(writer.pending) != 0 || writer.dropping {
		writer.flushLine("")
	}
}

// append 以 UTF-8 边界切分并共享预算，单帧编码后仍远小于协议上限。
func (capture *outputCapture) append(stream, text string) {
	for len(text) > 0 {
		remaining := OutputLimit - capture.output.Bytes
		if remaining == 0 {
			capture.output.Truncated = true
			return
		}
		length := min(len(text), chunkLimit, remaining)
		for length > 0 && !utf8.ValidString(text[:length]) {
			length--
		}
		if length == 0 {
			capture.output.Truncated = true
			return
		}
		capture.appendChunk(stream, text[:length])
		text = text[length:]
	}
}

// appendChunk 合并相邻同流片段，避免大量短行造成无界块元数据。
func (capture *outputCapture) appendChunk(stream, text string) {
	chunks := capture.output.Chunks
	if len(chunks) > 0 && chunks[len(chunks)-1].Stream == stream && len(chunks[len(chunks)-1].Text)+len(text) <= chunkLimit {
		capture.output.Chunks[len(chunks)-1].Text += text
	} else if len(chunks) < 1024 {
		capture.output.Chunks = append(chunks, Chunk{Index: len(chunks), Stream: stream, Text: text})
	} else {
		capture.output.Truncated = true
		return
	}
	capture.output.Bytes += len(text)
}

// snapshot 只在两个输出流都已结束后计算稳定摘要，重放不受网络分块影响。
func (capture *outputCapture) snapshot() Output {
	var text bytes.Buffer
	for _, chunk := range capture.output.Chunks {
		text.WriteString(chunk.Text)
	}
	digest := sha256.Sum256(text.Bytes())
	capture.output.Hash = hex.EncodeToString(digest[:])
	if capture.output.Chunks == nil {
		capture.output.Chunks = []Chunk{}
	}
	return capture.output
}
