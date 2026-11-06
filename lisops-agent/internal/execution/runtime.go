package execution

import (
	"context"
	"errors"
	"path/filepath"
	"runtime"
	"sort"
	"sync"
	"time"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/runner"
)

// Binding 来自本地已注册身份，不允许远端派发覆盖所属主机或恢复代际。
type Binding struct {
	HostID             string `json:"hostId"`
	AgentID            string `json:"agentId"`
	RecoveryGeneration string `json:"recoveryGeneration"`
}

// Runtime 跨 WSS 会话持有单个进程槽和持久账本，断线不会丢失执行所有权。
type Runtime struct {
	lock     sync.Mutex
	ledger   *Ledger
	binding  Binding
	lifetime context.Context
	stop     context.CancelFunc
	active   *protocol.TaskDispatch
	cancel   context.CancelFunc
	workers  sync.WaitGroup
	failure  error
}

// NewRuntime 为每份探针身份分配账本；Windows 保留明确拒绝入口，不创建执行账本。
func NewRuntime(directory string, binding Binding) (*Runtime, error) {
	controller := &Runtime{binding: binding}
	if runtime.GOOS != "linux" {
		return controller, nil
	}
	ledger, err := OpenLedger(directory)
	if err != nil {
		return nil, err
	}
	if err := ledger.bind(binding); err != nil {
		ledger.Close()
		return nil, err
	}
	controller.ledger = ledger
	return controller, nil
}

// Directory 在身份文件旁隔离执行数据，不与指标缓冲或其他探针混用。
func Directory(identityFile string) string {
	return filepath.Join(filepath.Dir(identityFile), "lisops-execution", filepath.Base(identityFile)+".ledger")
}

// Start 将执行生命周期绑定到整个客户端，不能使用单次网络会话的取消上下文。
func (controller *Runtime) Start(ctx context.Context) {
	controller.lock.Lock()
	defer controller.lock.Unlock()
	controller.lifetime, controller.stop = context.WithCancel(ctx)
}

// Close 先取消并等待执行与进程组清理，再释放账本进程锁。
func (controller *Runtime) Close() error {
	controller.lock.Lock()
	if controller.stop != nil {
		controller.stop()
	}
	controller.lock.Unlock()
	controller.workers.Wait()
	if controller.ledger != nil {
		return controller.ledger.Close()
	}
	return nil
}

// Submit 在身份、目录、摘要和期限验证后原子预留；重复投递仅重放结果。
func (controller *Runtime) Submit(request protocol.TaskDispatch) *protocol.TaskAck {
	controller.lock.Lock()
	defer controller.lock.Unlock()
	command, err := controller.validate(request)
	if err != nil {
		return rejected(request, err.Error())
	}
	previous, fresh, err := controller.ledger.Reserve(request)
	if err != nil {
		return rejected(request, err.Error())
	}
	if !fresh {
		if err := controller.ledger.Replay(request); err != nil {
			controller.failure = err
			return rejected(request, "EXECUTION_LEDGER_WRITE_FAILED")
		}
		if previous.State == "UNKNOWN" {
			return rejected(request, "EXECUTION_RESULT_UNKNOWN")
		}
		return nil
	}
	controller.launch(request, command)
	return nil
}

// validate 对新网络意图二次校验，未开启生命周期或账本写入失败时禁止继续执行。
func (controller *Runtime) validate(request protocol.TaskDispatch) (runner.Command, error) {
	if runtime.GOOS != "linux" {
		return runner.Command{}, errors.New("EXECUTION_PLATFORM_UNSUPPORTED")
	}
	if controller.failure != nil || controller.lifetime == nil || controller.lifetime.Err() != nil {
		return runner.Command{}, errors.New("EXECUTION_UNAVAILABLE")
	}
	if request.HostID != controller.binding.HostID || request.RecoveryGeneration != controller.binding.RecoveryGeneration {
		return runner.Command{}, errors.New("EXECUTION_BINDING_MISMATCH")
	}
	command, err := runner.Build(request.CommandID, request.CatalogVersion, request.Args)
	if err != nil {
		return command, err
	}
	if runner.Hash(command) != request.CommandHash {
		return command, errors.New("EXECUTION_HASH_CONFLICT")
	}
	if controller.active != nil && (controller.active.TaskID != request.TaskID || controller.active.Attempt != request.Attempt) {
		if _, err := controller.ledger.Lookup(request); err != nil {
			return command, errors.New("EXECUTION_BUSY")
		}
	}
	return command, controller.validateDeadline(request)
}

// validateDeadline 对新执行限制最长五分钟；已完成同次请求可在原期限后重放。
func (controller *Runtime) validateDeadline(request protocol.TaskDispatch) error {
	deadline, err := time.Parse(time.RFC3339Nano, request.Deadline)
	if err != nil || !protocol.ValidUTC(request.Deadline) || deadline.Sub(time.Now()) > 5*time.Minute {
		return errors.New("EXECUTION_DEADLINE_INVALID")
	}
	if deadline.After(time.Now()) {
		return nil
	}
	if _, err := controller.ledger.Lookup(request); err == nil {
		return nil
	}
	return errors.New("EXECUTION_DEADLINE_EXCEEDED")
}

// launch 只在账本预留成功后创建协程，实际开始证明先落盘再交付会话。
func (controller *Runtime) launch(request protocol.TaskDispatch, command runner.Command) {
	deadline, _ := time.Parse(time.RFC3339Nano, request.Deadline)
	ctx, cancel := context.WithDeadline(controller.lifetime, deadline)
	controller.active, controller.cancel = &request, cancel
	controller.workers.Add(1)
	go func() {
		defer controller.workers.Done()
		defer cancel()
		outcome := runner.Run(ctx, command, func(proof runner.Started) error { return controller.ledger.Started(request, proof) })
		controller.lock.Lock()
		defer controller.lock.Unlock()
		if err := controller.ledger.Complete(request, outcome); err != nil {
			controller.failure = err
		}
		controller.active, controller.cancel = nil, nil
	}()
}

// Cancel 仅停止相同 taskId/attempt/hash 的实际进程；终态与未知记录不伪造取消确认。
func (controller *Runtime) Cancel(request protocol.TaskCancel) *protocol.TaskAck {
	controller.lock.Lock()
	defer controller.lock.Unlock()
	if controller.active == nil {
		return rejectedCancel(request, "EXECUTION_NOT_RUNNING")
	}
	active := controller.active
	if active.TaskID != request.TaskID || active.Attempt != request.Attempt || active.CommandHash != request.CommandHash {
		return rejectedCancel(request, "EXECUTION_CANCEL_MISMATCH")
	}
	controller.cancel()
	return nil
}

// Pending 以确定顺序返回有限账项，网络发送失败后原内容仍在账本中。
func (controller *Runtime) Pending() ([]Record, error) {
	controller.lock.Lock()
	defer controller.lock.Unlock()
	if controller.failure != nil {
		return nil, controller.failure
	}
	if controller.ledger == nil {
		return nil, nil
	}
	records := controller.ledger.Pending()
	sort.Slice(records, func(left, right int) bool { return records[left].CreatedAt.Before(records[right].CreatedAt) })
	return records, nil
}

// Acknowledge 只处理本地持久记录；错误摘要不会删除任何输出。
func (controller *Runtime) Acknowledge(ack protocol.TaskResultAck) error {
	if controller.ledger == nil {
		return errors.New("EXECUTION_PLATFORM_UNSUPPORTED")
	}
	return controller.ledger.Acknowledge(ack)
}

// rejected 保持协议拒绝的单独事件语义，不发虚假的任务终态。
func rejected(request protocol.TaskDispatch, reason string) *protocol.TaskAck {
	return &protocol.TaskAck{TaskID: request.TaskID, Attempt: request.Attempt, CommandHash: request.CommandHash, Status: "REJECTED", Reason: reason}
}

// rejectedCancel 对未确认停止的取消只回拒绝事件，保留平台原任务状态。
func rejectedCancel(request protocol.TaskCancel, reason string) *protocol.TaskAck {
	return &protocol.TaskAck{TaskID: request.TaskID, Attempt: request.Attempt, CommandHash: request.CommandHash, Status: "REJECTED", Reason: reason}
}
