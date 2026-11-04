package runner

import (
	"strings"
	"sync"
	"testing"
	"unicode/utf8"
)

// TestOutputRedactsEverySecretSplit 验证假密钥在任意写入切分处均不会落入持久内容。
func TestOutputRedactsEverySecretSplit(t *testing.T) {
	line := "prefix password=fixture-secret token=fixture-token Bearer fixture-bearer\n"
	for split := 1; split < len(line); split++ {
		capture := &outputCapture{}
		writer := &streamWriter{capture: capture, stream: "stdout"}
		writer.Write([]byte(line[:split]))
		writer.Write([]byte(line[split:]))
		writer.finish()
		for _, chunk := range capture.snapshot().Chunks {
			if strings.Contains(chunk.Text, "fixture-") {
				t.Fatalf("split %d leaked %q", split, chunk.Text)
			}
		}
	}
}

// TestOutputBudgetIsSharedAndDrains 两条流并发超过预算时仍完整消费输入且合计输出不超限。
func TestOutputBudgetIsSharedAndDrains(t *testing.T) {
	capture := &outputCapture{}
	var writers sync.WaitGroup
	for _, stream := range []string{"stdout", "stderr"} {
		writers.Add(1)
		go func(stream string) {
			defer writers.Done()
			writer := &streamWriter{capture: capture, stream: stream}
			line := []byte(strings.Repeat("测", 100) + "\n")
			for count := 0; count < 20000; count++ {
				if n, err := writer.Write(line); n != len(line) || err != nil {
					t.Errorf("drain: %d %v", n, err)
				}
			}
			writer.finish()
		}(stream)
	}
	writers.Wait()
	output := capture.snapshot()
	if output.Bytes > OutputLimit || !output.Truncated || output.Received != int64(40000*301) || len(output.Chunks) > 1024 {
		t.Fatalf("budget invalid: bytes=%d received=%d chunks=%d truncated=%v", output.Bytes, output.Received, len(output.Chunks), output.Truncated)
	}
	for index, chunk := range output.Chunks {
		if chunk.Index != index || len(chunk.Text) > chunkLimit || !utf8.ValidString(chunk.Text) {
			t.Fatal("invalid chunk")
		}
	}
}

// TestOversizedLineIsHiddenBoundedly 验证无换行超长输出不积累内存或泄露被截断秘密。
func TestOversizedLineIsHiddenBoundedly(t *testing.T) {
	capture := &outputCapture{}
	writer := &streamWriter{capture: capture, stream: "stderr"}
	writer.Write([]byte("password=" + strings.Repeat("x", 10*1024*1024)))
	if len(writer.pending) > lineLimit {
		t.Fatal("unbounded pending line")
	}
	writer.finish()
	output := capture.snapshot()
	if !output.Truncated || output.Bytes > 100 || len(output.Chunks) != 1 || strings.Contains(output.Chunks[0].Text, "xxx") {
		t.Fatal("oversized line not hidden")
	}
}

// TestOpaqueSourceNeverLeaksLaterPrivateBody 防止超长起始行或非法编码使后续秘密状态丢失。
func TestOpaqueSourceNeverLeaksLaterPrivateBody(t *testing.T) {
	for _, prefix := range []string{strings.Repeat("x", lineLimit+1), "broken\x00line", "broken\xffline"} {
		capture := &outputCapture{}
		writer := &streamWriter{capture: capture, stream: "stdout"}
		writer.Write([]byte(prefix + "\nfixture-private-body\n"))
		writer.finish()
		output := capture.snapshot()
		if !output.Truncated {
			t.Fatal("opaque source was reported complete")
		}
		for _, chunk := range output.Chunks {
			if strings.Contains(chunk.Text, "fixture-private-body") {
				t.Fatal("opaque secret body leaked")
			}
		}
	}
}
