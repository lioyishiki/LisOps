package execution

import (
	"context"
	"strings"
	"testing"
	"time"
)

// TestRuntimeExecutesOnceAndReplays 真实 Linux 命令重复投递不增加实际 PID 或执行账项。
func TestRuntimeExecutesOnceAndReplays(t *testing.T) {
	request := dispatchFixture()
	binding := Binding{HostID: request.HostID, AgentID: "903556840850362367", RecoveryGeneration: request.RecoveryGeneration}
	controller, err := NewRuntime(ledgerDirectory(t), binding)
	if err != nil {
		t.Fatal(err)
	}
	controller.Start(context.Background())
	defer controller.Close()
	if ack := controller.Submit(request); ack != nil {
		t.Fatal(ack)
	}
	var completed Record
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		records, err := controller.Pending()
		if err != nil {
			t.Fatal(err)
		}
		if len(records) == 1 && records[0].State == "COMPLETED" {
			completed = records[0]
			break
		}
		time.Sleep(time.Millisecond)
	}
	if completed.Outcome == nil || completed.Outcome.Status != "SUCCEEDED" || completed.Started == nil {
		t.Fatalf("missing real completion: %+v", completed)
	}
	for range 100 {
		if ack := controller.Submit(request); ack != nil {
			t.Fatal(ack)
		}
	}
	records, err := controller.Pending()
	if err != nil {
		t.Fatal(err)
	}
	if len(records) != 1 || records[0].Started.PID != completed.Started.PID || records[0].Outcome.Output.Hash != completed.Outcome.Output.Hash {
		t.Fatal("replay started again")
	}
}

// TestRuntimeRejectsUntrustedBindingsAndDeadline 未授权主机、旧恢复代际与过期请求不能创建账项。
func TestRuntimeRejectsUntrustedBindingsAndDeadline(t *testing.T) {
	request := dispatchFixture()
	binding := Binding{HostID: request.HostID, AgentID: "903556840850362367", RecoveryGeneration: request.RecoveryGeneration}
	controller, err := NewRuntime(ledgerDirectory(t), binding)
	if err != nil {
		t.Fatal(err)
	}
	controller.Start(context.Background())
	defer controller.Close()
	for _, mutation := range []string{"host", "generation", "hash", "deadline"} {
		invalid := request
		switch mutation {
		case "host":
			invalid.HostID = "903556840850362371"
		case "generation":
			invalid.RecoveryGeneration = strings.Repeat("B", 43)
		case "hash":
			invalid.CommandHash = strings.Repeat("a", 64)
		case "deadline":
			invalid.Deadline = time.Now().Add(-time.Second).UTC().Format(time.RFC3339Nano)
		}
		if ack := controller.Submit(invalid); ack == nil || ack.Status != "REJECTED" {
			t.Fatal("untrusted request accepted", mutation)
		}
	}
	records, err := controller.Pending()
	if err != nil || len(records) != 0 {
		t.Fatal("rejected request reserved a process", err)
	}
}
