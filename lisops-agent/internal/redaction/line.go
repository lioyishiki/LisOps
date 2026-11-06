// Package redaction 统一日志证据与执行输出的敏感信息规则。
package redaction

import (
	"errors"
	"regexp"
	"strings"
)

var bearerSecret = regexp.MustCompile(`(?i)\bBearer\s+[^\s,;"']+`)
var namedSecret = regexp.MustCompile(`(?i)["']?\b(password|passwd|pwd|token|secret|api[_-]?key|access[_-]?key)\b["']?\s*[:=]\s*("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[^\s,;}]+)`)
var headerSecret = regexp.MustCompile(`(?i)["']?\b(authorization|cookie|connection[_-]?string)\b["']?\s*[:=].*$`)
var connectionSecret = regexp.MustCompile(`(?i)\b[a-z][a-z0-9+.-]*://[^\s/@:]+:[^\s/@]+@[^\s]+`)
var privateBegin = regexp.MustCompile(`-----BEGIN [A-Z ]*PRIVATE KEY-----`)
var privateEnd = regexp.MustCompile(`-----END [A-Z ]*PRIVATE KEY-----`)

// LineRedactor 保持 PEM 多行秘密状态，失败时禁止回退原文外发。
type LineRedactor struct{ privateBlock bool }

// Redact 在任何编码前去除已知秘密、凭据 URI 与跨行私钥，拒绝含 NUL 的二进制内容。
func (redactor *LineRedactor) Redact(line string) (string, error) {
	if strings.ContainsRune(line, '\x00') {
		return "", errors.New("LOG_REDACTION_FAILED")
	}
	if privateBegin.MatchString(line) {
		redactor.privateBlock = true
	}
	if redactor.privateBlock {
		if privateEnd.MatchString(line) {
			redactor.privateBlock = false
		}
		return "[REDACTED_PRIVATE_KEY]", nil
	}
	line = bearerSecret.ReplaceAllString(line, "Bearer [REDACTED]")
	line = connectionSecret.ReplaceAllString(line, "[REDACTED_CONNECTION]")
	line = namedSecret.ReplaceAllString(line, "$1=[REDACTED]")
	line = headerSecret.ReplaceAllString(line, "$1=[REDACTED]")
	return strings.Map(func(character rune) rune {
		if character < 32 && character != '\t' {
			return -1
		}
		return character
	}, line), nil
}
