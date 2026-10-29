package evidence

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
)

// LogLine 保存已解析时间与传输前脱敏文本，未经解析时间的原文不会外发。
type LogLine struct {
	Timestamp string `json:"timestamp"`
	Text      string `json:"text"`
}

// LogExcerpt 保存批准日志源的时间窗口、已脱敏行及无法解析时间的行数。
type LogExcerpt struct {
	Lines            []LogLine `json:"lines"`
	SourceID         string    `json:"sourceId"`
	WindowStart      string    `json:"windowStart"`
	WindowEnd        string    `json:"windowEnd"`
	UnparseableLines int       `json:"unparseableLines"`
}

// logResponse 仅从 sourceId 白名单查找固定文件，客户端不能提交路径。
func (dispatcher *Dispatcher) logResponse(ctx context.Context, request Request) Response {
	var approved *config.LogSource
	for index := range dispatcher.Sources {
		if dispatcher.Sources[index].SourceID == *request.Parameters.SourceID {
			approved = &dispatcher.Sources[index]
			break
		}
	}
	if approved == nil {
		return rejection(request, "REJECTED", "LOG_SOURCE_NOT_APPROVED")
	}
	file, cleanup, err := openLogSource(*approved)
	if err != nil {
		return rejection(request, "REJECTED", "LOG_SOURCE_UNSAFE_OR_UNREADABLE")
	}
	defer cleanup()
	before, err := file.Stat()
	if err != nil {
		return rejection(request, "UNAVAILABLE", "LOG_SOURCE_UNAVAILABLE")
	}
	excerpt, truncated, err := readLogWindow(ctx, file, request)
	if err != nil {
		return rejection(request, "REJECTED", err.Error())
	}
	after, err := file.Stat()
	current, pathErr := os.Lstat(filepath.Join(approved.Directory, approved.File))
	if err != nil || after.Size() < before.Size() || pathErr != nil || !os.SameFile(before, current) || verifyLogSource(file) != nil {
		return rejection(request, "REJECTED", "LOG_SOURCE_ROTATED")
	}
	return Response{EvidenceType: request.EvidenceType, HostID: request.HostID, Status: "AVAILABLE", Reason: "OK", CollectedAt: time.Now().UTC().Format(time.RFC3339Nano), Source: approved.SourceID, Truncated: truncated, Quality: logQuality(excerpt, truncated), Content: excerpt}
}

// logQuality 明确指出时间解析缺失和读取限额，不把跳过的日志冒充完整。
func logQuality(excerpt LogExcerpt, truncated bool) []string {
	quality := []string{}
	if excerpt.UnparseableLines > 0 {
		quality = append(quality, "UNPARSEABLE_TIMESTAMP")
	}
	if truncated {
		quality = append(quality, "TRUNCATED")
	}
	return quality
}

// readLogWindow 流式扫描至多四 MiB 原文并仅保留窗口内脱敏后的二百行和六十四 KiB。
func readLogWindow(ctx context.Context, file *os.File, request Request) (LogExcerpt, bool, error) {
	start, _ := time.Parse(time.RFC3339Nano, *request.Parameters.Start)
	end, _ := time.Parse(time.RFC3339Nano, *request.Parameters.End)
	excerpt := LogExcerpt{Lines: []LogLine{}, SourceID: *request.Parameters.SourceID, WindowStart: *request.Parameters.Start, WindowEnd: *request.Parameters.End}
	limited := &io.LimitedReader{R: file, N: 4 * 1024 * 1024}
	scanner := bufio.NewScanner(limited)
	scanner.Buffer(make([]byte, 4096), 65537)
	redactor := logRedactor{}
	truncated := false
	for scanner.Scan() {
		if ctx.Err() != nil {
			return excerpt, false, errors.New("EVIDENCE_DEADLINE_EXCEEDED")
		}
		raw := scanner.Text()
		if !utf8.ValidString(raw) {
			return excerpt, false, errors.New("LOG_ENCODING_REJECTED")
		}
		text, err := redactor.redact(raw)
		if err != nil {
			return excerpt, false, err
		}
		stamp, parsed := logTimestamp(raw)
		if !parsed {
			excerpt.UnparseableLines++
			continue
		}
		if stamp.Before(start) || !stamp.Before(end) {
			continue
		}
		if len(excerpt.Lines) >= request.Parameters.Limit {
			truncated = true
			break
		}
		candidate := LogLine{Timestamp: stamp.UTC().Format(time.RFC3339Nano), Text: text}
		excerpt.Lines = append(excerpt.Lines, candidate)
		encoded, err := json.Marshal(excerpt)
		if err != nil {
			return excerpt, false, errors.New("LOG_REDACTION_FAILED")
		}
		if len(encoded) > 65536 {
			excerpt.Lines = excerpt.Lines[:len(excerpt.Lines)-1]
			truncated = true
			break
		}
	}
	if scanner.Err() != nil {
		return excerpt, false, errors.New("LOG_LINE_TOO_LARGE_OR_UNREADABLE")
	}
	if limited.N == 0 {
		truncated = true
	}
	return excerpt, truncated, nil
}

// logTimestamp 只接受预登记解析器支持的行首 RFC3339 UTC 时间，其他行显式缺失。
func logTimestamp(line string) (time.Time, bool) {
	token, _, _ := strings.Cut(line, " ")
	stamp, err := time.Parse(time.RFC3339Nano, token)
	return stamp, err == nil && strings.HasSuffix(token, "Z")
}
