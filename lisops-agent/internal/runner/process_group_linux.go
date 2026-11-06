package runner

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"syscall"
	"time"

	"golang.org/x/sys/unix"
)

// runCommand 固定环境与工作目录，仅以 ExtraFiles 保留的可信 inode 启动进程。
func runCommand(ctx context.Context, command Command, started func(Started) error) Outcome {
	validated, err := Build(command.ID, 1, command.Args)
	if err != nil || validated.Path != command.Path {
		return failure("COMMAND_CATALOG_REJECTED")
	}
	if ctx.Err() != nil {
		return failure("EXECUTION_DEADLINE_EXCEEDED")
	}
	executable, err := openExecutable(command)
	if err != nil {
		return failure(err.Error())
	}
	defer executable.Close()
	cmd := exec.Command("/proc/self/fd/3", command.Args...)
	cmd.Args[0] = command.Path
	cmd.ExtraFiles = []*os.File{executable}
	cmd.Dir = "/"
	cmd.Env = []string{"LANG=C", "LC_ALL=C"}
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	return executeAndWait(ctx, cmd, started)
}

// executeAndWait 持久化开始确认后等待真实退出；输出复制线程始终排空两条管道。
func executeAndWait(ctx context.Context, cmd *exec.Cmd, started func(Started) error) Outcome {
	capture := &outputCapture{}
	stdout := &streamWriter{capture: capture, stream: "stdout"}
	stderr := &streamWriter{capture: capture, stream: "stderr"}
	cmd.Stdout, cmd.Stderr = stdout, stderr
	cmd.WaitDelay = 4 * time.Second
	if err := cmd.Start(); err != nil {
		return failure("EXECUTION_START_FAILED")
	}
	proof := Started{PID: cmd.Process.Pid, At: time.Now().UTC()}
	startErr := started(proof)
	completed := make(chan error, 1)
	go func() { completed <- cmd.Wait() }()
	outcome := waitForTermination(ctx, cmd, completed, startErr)
	stdout.finish()
	stderr.finish()
	outcome.Started = &proof
	outcome.Output = capture.snapshot()
	outcome.FinishedAt = time.Now().UTC()
	return outcome
}

// waitForTermination 将取消与超时区别记录；只有已回收的进程组才可报告确认终止。
func waitForTermination(ctx context.Context, cmd *exec.Cmd, completed <-chan error, startErr error) Outcome {
	if startErr != nil {
		return terminateGroup(cmd, completed, "FAILED", "EXECUTION_START_PERSIST_FAILED")
	}
	select {
	case err := <-completed:
		// 主进程退出后仍清理可能继承管道的后代，禁止留下脱离管理的任务进程。
		_ = unix.Kill(-cmd.Process.Pid, unix.SIGKILL)
		exit := cmd.ProcessState.ExitCode()
		if err == nil {
			return Outcome{Status: "SUCCEEDED", ExitCode: &exit, Reason: "COMPLETED"}
		}
		return Outcome{Status: "FAILED", ExitCode: &exit, Reason: "PROCESS_EXIT_FAILED"}
	case <-ctx.Done():
		if errors.Is(ctx.Err(), context.DeadlineExceeded) {
			return terminateGroup(cmd, completed, "TIMED_OUT", "EXECUTION_DEADLINE_EXCEEDED")
		}
		return terminateGroup(cmd, completed, "CANCELLED", "EXECUTION_CANCELLED")
	}
}

// terminateGroup 先 TERM，再至多四秒 KILL；等待进程回收后才形成终态证明。
func terminateGroup(cmd *exec.Cmd, completed <-chan error, status, reason string) Outcome {
	_ = unix.Kill(-cmd.Process.Pid, unix.SIGTERM)
	timer := time.NewTimer(4 * time.Second)
	defer timer.Stop()
	select {
	case <-completed:
	case <-timer.C:
		_ = unix.Kill(-cmd.Process.Pid, unix.SIGKILL)
		<-completed
	}
	_ = unix.Kill(-cmd.Process.Pid, unix.SIGKILL)
	exit := cmd.ProcessState.ExitCode()
	return Outcome{Status: status, ExitCode: &exit, Reason: reason}
}
