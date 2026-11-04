// Package execution 保存受控执行意图和结果，处理持久幂等、断线重放与未知窗口隔离。
package execution

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/runner"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/securefile"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/strictjson"
)

const ledgerEntries = 4096
const ledgerBytes = 64 * 1024 * 1024
const recordBytes = 8 * 1024 * 1024

// Record 将原始派发、实际开始证明及脱敏结果绑定为不可换命令的执行账项。
type Record struct {
	Request      protocol.TaskDispatch `json:"request"`
	State        string                `json:"state"`
	Started      *runner.Started       `json:"started"`
	Outcome      *runner.Outcome       `json:"outcome"`
	Acknowledged bool                  `json:"acknowledged"`
	CreatedAt    time.Time             `json:"createdAt"`
}

// Ledger 在进程间持有排他文件锁，原子文件保存每个 taskId/attempt 的完整证据。
type Ledger struct {
	lock      sync.Mutex
	directory string
	lease     *os.File
	records   map[string]Record
	sizes     map[string]int
	bytes     int
}

// OpenLedger 恢复有限受保护账本；未完成执行仅标记未知，绝不自动重跑。
func OpenLedger(directory string) (*Ledger, error) {
	if err := os.MkdirAll(directory, 0700); err != nil {
		return nil, errors.New("EXECUTION_LEDGER_UNAVAILABLE")
	}
	if err := validateLedgerDirectory(directory); err != nil {
		return nil, err
	}
	lease, err := lockLedger(directory)
	if err != nil {
		return nil, err
	}
	ledger := &Ledger{directory: directory, lease: lease, records: make(map[string]Record), sizes: make(map[string]int)}
	if err := ledger.restore(); err != nil {
		ledger.Close()
		return nil, err
	}
	return ledger, nil
}

// Close 仅在全部执行协程停止后释放进程锁，避免另一个探针同时使用该账本。
func (ledger *Ledger) Close() error { return ledger.lease.Close() }

// Reserve 原子预留执行；相同摘要幂等返回，摘要冲突和旧未知窗口均拒绝启动。
func (ledger *Ledger) Reserve(request protocol.TaskDispatch) (Record, bool, error) {
	ledger.lock.Lock()
	defer ledger.lock.Unlock()
	if !protocol.ValidEntityID(request.TaskID) || request.Attempt < 1 || request.Attempt > 100 {
		return Record{}, false, errors.New("EXECUTION_IDENTITY_INVALID")
	}
	if err := validateStoredRequest(request); err != nil {
		return Record{}, false, err
	}
	key := recordKey(request.TaskID, request.Attempt)
	if previous, exists := ledger.records[key]; exists {
		if previous.Request.CommandHash != request.CommandHash {
			return Record{}, false, errors.New("EXECUTION_HASH_CONFLICT")
		}
		return previous, false, nil
	}
	return ledger.reserveFresh(request)
}

// reserveFresh 仅处理新的持久意图；未知进程与同任务在途次数都不能被新预留越过。
func (ledger *Ledger) reserveFresh(request protocol.TaskDispatch) (Record, bool, error) {
	for _, record := range ledger.records {
		if record.State == "UNKNOWN" {
			return Record{}, false, errors.New("EXECUTION_UNKNOWN_REQUIRES_REVIEW")
		}
		if record.Request.TaskID == request.TaskID && record.State != "COMPLETED" {
			return Record{}, false, errors.New("EXECUTION_ATTEMPT_ACTIVE")
		}
	}
	if len(ledger.records) >= ledgerEntries || ledger.bytes+recordBytes > ledgerBytes {
		return Record{}, false, errors.New("EXECUTION_LEDGER_FULL")
	}
	record := Record{Request: request, State: "RESERVED", CreatedAt: time.Now().UTC()}
	record.Request.Args = append([]string{}, request.Args...)
	err := ledger.save(record)
	return record, err == nil, err
}

// Lookup 读取同一执行的历史证据，确认后的记录同样支持原期限后幂等重放。
func (ledger *Ledger) Lookup(request protocol.TaskDispatch) (Record, error) {
	ledger.lock.Lock()
	defer ledger.lock.Unlock()
	return ledger.match(request.TaskID, request.Attempt, request.CommandHash)
}

// Started 保存实际 PID 后才允许对外发送开始确认；预留记录不能伪装已启动。
func (ledger *Ledger) Started(request protocol.TaskDispatch, proof runner.Started) error {
	ledger.lock.Lock()
	defer ledger.lock.Unlock()
	record, err := ledger.match(request.TaskID, request.Attempt, request.CommandHash)
	if err != nil {
		return err
	}
	if record.State != "RESERVED" {
		return errors.New("EXECUTION_LEDGER_STATE_CONFLICT")
	}
	record.State, record.Started = "RUNNING", &proof
	return ledger.save(record)
}

// Complete 原子保存最终输出与退出证明，网络重放只读取这份持久结果。
func (ledger *Ledger) Complete(request protocol.TaskDispatch, outcome runner.Outcome) error {
	ledger.lock.Lock()
	defer ledger.lock.Unlock()
	record, err := ledger.match(request.TaskID, request.Attempt, request.CommandHash)
	if err != nil {
		return err
	}
	if record.State != "RUNNING" && record.State != "RESERVED" {
		return errors.New("EXECUTION_LEDGER_STATE_CONFLICT")
	}
	record.State, record.Outcome = "COMPLETED", &outcome
	return ledger.save(record)
}

// Acknowledge 校验完整摘要后只去除待发标记，保留账项及原结果用于重复派发重放。
func (ledger *Ledger) Acknowledge(ack protocol.TaskResultAck) error {
	ledger.lock.Lock()
	defer ledger.lock.Unlock()
	record, err := ledger.match(ack.TaskID, ack.Attempt, ack.CommandHash)
	if err != nil {
		return err
	}
	if record.Outcome == nil || record.Outcome.Output.Hash != ack.OutputHash {
		return errors.New("EXECUTION_RESULT_ACK_CONFLICT")
	}
	if record.Acknowledged {
		return nil
	}
	record.Acknowledged = true
	return ledger.save(record)
}

// Pending 返回未确认记录的只读快照，调用方不得修改嵌套的结果及分块。
func (ledger *Ledger) Pending() []Record {
	ledger.lock.Lock()
	defer ledger.lock.Unlock()
	records := make([]Record, 0)
	for _, record := range ledger.records {
		if !record.Acknowledged {
			records = append(records, record)
		}
	}
	return records
}

// Replay 重新标记已完成同次执行待发送；不会清空结果或创建新进程。
func (ledger *Ledger) Replay(request protocol.TaskDispatch) error {
	ledger.lock.Lock()
	defer ledger.lock.Unlock()
	record, err := ledger.match(request.TaskID, request.Attempt, request.CommandHash)
	if err != nil {
		return err
	}
	if !record.Acknowledged {
		return nil
	}
	record.Acknowledged = false
	return ledger.save(record)
}

// match 统一账项身份检查，禁止其他 attempt 或摘要确认现有结果。
func (ledger *Ledger) match(taskID string, attempt int, hash string) (Record, error) {
	record, exists := ledger.records[recordKey(taskID, attempt)]
	if !exists || record.Request.CommandHash != hash {
		return Record{}, errors.New("EXECUTION_LEDGER_MISMATCH")
	}
	return record, nil
}

// save 在内存可见前完成受保护原子写入，磁盘失败不会放行进程启动。
func (ledger *Ledger) save(record Record) error {
	key := recordKey(record.Request.TaskID, record.Request.Attempt)
	encoded, err := json.Marshal(record)
	if err != nil || len(encoded) > recordBytes || ledger.bytes-ledger.sizes[key]+len(encoded) > ledgerBytes {
		return errors.New("EXECUTION_LEDGER_FULL")
	}
	if err := securefile.Replace(filepath.Join(ledger.directory, key+".json"), encoded); err != nil {
		return err
	}
	ledger.bytes += len(encoded) - ledger.sizes[key]
	ledger.sizes[key] = len(encoded)
	ledger.records[key] = record
	return nil
}

// restore 严格校验来源及数量，恢复中间态时保留实际 PID 证据并隔离未知执行。
func (ledger *Ledger) restore() error {
	entries, err := os.ReadDir(ledger.directory)
	if err != nil {
		return err
	}
	if len(entries) > ledgerEntries+2 {
		return errors.New("EXECUTION_LEDGER_FULL")
	}
	for _, entry := range entries {
		if entry.Name() == "execution.lock" || entry.Name() == "binding.json" {
			continue
		}
		if removed, err := securefile.RemoveTemporary(ledger.directory, entry.Name()); err != nil {
			return err
		} else if removed {
			continue
		}
		if err := ledger.restoreRecord(entry.Name()); err != nil {
			return err
		}
	}
	return nil
}

// restoreRecord 不接受伪造路径、损坏 JSON 或超过预算的历史账项。
func (ledger *Ledger) restoreRecord(name string) error {
	if !strings.HasSuffix(name, ".json") {
		return errors.New("EXECUTION_LEDGER_INVALID")
	}
	encoded, err := securefile.Read(filepath.Join(ledger.directory, name), recordBytes)
	var record Record
	if err != nil || strictjson.Decode(encoded, &record) != nil || recordKey(record.Request.TaskID, record.Request.Attempt)+".json" != name || !protocol.ValidEntityID(record.Request.TaskID) {
		return errors.New("EXECUTION_LEDGER_INVALID")
	}
	if err := validateStoredRecord(record); err != nil {
		return err
	}
	key := recordKey(record.Request.TaskID, record.Request.Attempt)
	ledger.records[key], ledger.sizes[key] = record, len(encoded)
	ledger.bytes += len(encoded)
	if ledger.bytes > ledgerBytes {
		return errors.New("EXECUTION_LEDGER_FULL")
	}
	switch record.State {
	case "RESERVED", "RUNNING":
		record.State = "UNKNOWN"
		record.Outcome = unknownOutcome(record)
		return ledger.save(record)
	case "UNKNOWN":
		return nil
	case "COMPLETED":
		if record.Outcome != nil {
			return nil
		}
	}
	return errors.New("EXECUTION_LEDGER_INVALID")
}

// recordKey 仅由已校验十进制身份与执行次数组成，不接受调用方指定文件名。
func recordKey(taskID string, attempt int) string { return taskID + "-" + strconv.Itoa(attempt) }
