package execution

import (
	"crypto/sha256"
	"encoding/hex"
	"path/filepath"
	"reflect"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/runner"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/securefile"
)

// dispatchFixture 返回无秘密、真实只读目录的测试意图。
func dispatchFixture() protocol.TaskDispatch {
	command, _ := runner.Build("uname", 1, []string{"-a"})
	return protocol.TaskDispatch{TaskID: "903556840850362369", Attempt: 1, HostID: "903556840850362368", CommandID: "uname", CatalogVersion: 1, Args: []string{"-a"}, CommandHash: runner.Hash(command), Deadline: time.Now().Add(time.Minute).UTC().Format(time.RFC3339Nano), RecoveryGeneration: strings.Repeat("A", 43)}
}

// ledgerDirectory 让生产入口创建独占子目录，避免 testing.TempDir 默认的共享遍历权限。
func ledgerDirectory(t *testing.T) string { return filepath.Join(t.TempDir(), "ledger") }

// TestLedgerConcurrentReservationAndHashConflict 验证同次投递100次只产生一个可启动预留。
func TestLedgerConcurrentReservationAndHashConflict(t *testing.T) {
	ledger, err := OpenLedger(ledgerDirectory(t))
	if err != nil {
		t.Fatal(err)
	}
	defer ledger.Close()
	var fresh atomic.Int32
	var goroutines sync.WaitGroup
	request := dispatchFixture()
	for range 100 {
		goroutines.Add(1)
		go func() {
			defer goroutines.Done()
			_, created, err := ledger.Reserve(request)
			if err != nil {
				t.Error(err)
			}
			if created {
				fresh.Add(1)
			}
		}()
	}
	goroutines.Wait()
	if fresh.Load() != 1 {
		t.Fatal("duplicate start permits", fresh.Load())
	}
	request.CommandHash = strings.Repeat("b", 64)
	if _, _, err := ledger.Reserve(request); err == nil {
		t.Fatal("hash conflict accepted")
	}
}

// TestLedgerUnknownRecoveryNeverRestarts 验证预留和已启动的崩溃窗口均持久隔离。
func TestLedgerUnknownRecoveryNeverRestarts(t *testing.T) {
	for _, stage := range []string{"RESERVED", "RUNNING"} {
		t.Run(stage, func(t *testing.T) {
			directory := ledgerDirectory(t)
			ledger, err := OpenLedger(directory)
			if err != nil {
				t.Fatal(err)
			}
			request := dispatchFixture()
			if _, _, err := ledger.Reserve(request); err != nil {
				t.Fatal(err)
			}
			if stage == "RUNNING" {
				if err := ledger.Started(request, runner.Started{PID: 123, At: time.Now().UTC()}); err != nil {
					t.Fatal(err)
				}
			}
			ledger.Close()
			recovered, err := OpenLedger(directory)
			if err != nil {
				t.Fatal(err)
			}
			defer recovered.Close()
			record, fresh, err := recovered.Reserve(request)
			if err != nil || fresh || record.State != "UNKNOWN" || record.Outcome == nil || !record.Outcome.RequiresManualReview || record.Outcome.Reason != "EXECUTION_RESULT_UNKNOWN" {
				t.Fatalf("unsafe recovery: %+v %v %v", record, fresh, err)
			}
			request.TaskID = "903556840850362370"
			if _, _, err := recovered.Reserve(request); err == nil {
				t.Fatal("unknown process did not block a new task")
			}
		})
	}
}

// TestLedgerCompletedResultReplayAndConfirmation 验证完成结果重放稳定且错误确认不删除输出。
func TestLedgerCompletedResultReplayAndConfirmation(t *testing.T) {
	directory := ledgerDirectory(t)
	ledger, err := OpenLedger(directory)
	if err != nil {
		t.Fatal(err)
	}
	request := dispatchFixture()
	ledger.Reserve(request)
	digest := sha256.Sum256([]byte("Linux\n"))
	outcome := runner.Outcome{Status: "SUCCEEDED", FinishedAt: time.Now().UTC(), Reason: "COMPLETED", Output: runner.Output{Bytes: 6, Chunks: []runner.Chunk{{Index: 0, Stream: "stdout", Text: "Linux\n"}}, Hash: hex.EncodeToString(digest[:])}}
	if err := ledger.Complete(request, outcome); err != nil {
		t.Fatal(err)
	}
	ack := protocol.TaskResultAck{TaskID: request.TaskID, Attempt: 1, CommandHash: request.CommandHash, OutputHash: strings.Repeat("f", 64)}
	if err := ledger.Acknowledge(ack); err == nil || len(ledger.Pending()) != 1 {
		t.Fatal("invalid ack changed retention")
	}
	ack.OutputHash = outcome.Output.Hash
	if err := ledger.Acknowledge(ack); err != nil {
		t.Fatal(err)
	}
	ledger.Close()
	ledger, err = OpenLedger(directory)
	if err != nil {
		t.Fatal(err)
	}
	defer ledger.Close()
	for range 100 {
		record, fresh, err := ledger.Reserve(request)
		if err != nil || fresh || !reflect.DeepEqual(record.Outcome, &outcome) {
			t.Fatalf("replay changed result: %+v %v", record, err)
		}
	}
}

// TestLedgerSingleProcessLease 验证同目录不会被两个探针并行执行。
func TestLedgerSingleProcessLease(t *testing.T) {
	directory := ledgerDirectory(t)
	ledger, err := OpenLedger(directory)
	if err != nil {
		t.Fatal(err)
	}
	defer ledger.Close()
	if second, err := OpenLedger(directory); err == nil {
		second.Close()
		t.Fatal("second owner accepted")
	}
}

// TestLedgerRejectsCorruptedRecord 验证缺失语义字段不能被恢复成全新可执行意图。
func TestLedgerRejectsCorruptedRecord(t *testing.T) {
	directory := ledgerDirectory(t)
	ledger, err := OpenLedger(directory)
	if err != nil {
		t.Fatal(err)
	}
	request := dispatchFixture()
	if _, _, err := ledger.Reserve(request); err != nil {
		t.Fatal(err)
	}
	ledger.Close()
	path := filepath.Join(directory, recordKey(request.TaskID, request.Attempt)+".json")
	if err := securefile.Replace(path, []byte(`{"request":{"taskId":"`+request.TaskID+`","attempt":1},"state":"RESERVED"}`)); err != nil {
		t.Fatal(err)
	}
	if reopened, err := OpenLedger(directory); err == nil {
		reopened.Close()
		t.Fatal("corrupt intent accepted")
	}
}
