package evidence

import "github.com/lioyishiki/LisOps/lisops-agent/internal/redaction"

// logRedactor 保持 PEM 多行秘密状态，失败时禁止回退原文外发。
type logRedactor struct{ lines redaction.LineRedactor }

// redact 在任何编码前去除已知秘密、凭据 URI 与跨行私钥，拒绝含 NUL 的二进制内容。
func (redactor *logRedactor) redact(line string) (string, error) {
	return redactor.lines.Redact(line)
}
