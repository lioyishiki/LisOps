package runner

import (
	"strings"
	"testing"
)

// TestCatalogRejectsShellAndUnknownPaths 验证目录边界拒绝解释器、路径和注入文本。
func TestCatalogRejectsShellAndUnknownPaths(t *testing.T) {
	for _, argument := range []string{"; touch marker", "$(touch marker)", "-a\nwhoami", "/tmp/script", "--help", ""} {
		if _, err := Build("uname", 1, []string{argument}); err == nil {
			t.Fatalf("accepted argument %q", argument)
		}
	}
	for _, id := range []string{"sh", "/usr/bin/uname", "../uname", "", "powershell"} {
		if _, err := Build(id, 1, []string{}); err == nil {
			t.Fatalf("accepted command %q", id)
		}
	}
	if _, err := Build("id", 2, []string{}); err == nil {
		t.Fatal("accepted unknown catalog version")
	}
	if _, err := Build("uname", 1, nil); err == nil {
		t.Fatal("accepted null argv")
	}
}

// TestCommandHashMatchesWireFixture 固定跨语言规范化摘要，防止参数拼接语义漂移。
func TestCommandHashMatchesWireFixture(t *testing.T) {
	command, err := Build("uname", 1, []string{})
	if err != nil {
		t.Fatal(err)
	}
	if Hash(command) != "182013c591712473963f2a46e1f8dbe1e7ee0470326961882360bbbf31005fad" {
		t.Fatal("wire hash differs", Hash(command))
	}
	if strings.Contains(command.Path, " ") || command.Path != "/usr/bin/uname" {
		t.Fatal(command.Path)
	}
}
