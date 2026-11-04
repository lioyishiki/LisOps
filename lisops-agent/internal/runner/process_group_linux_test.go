package runner

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

// TestLinuxTrustedReadOnlyCommands 真实启动固定 inode，不依赖 shell 或伪造成功输出。
func TestLinuxTrustedReadOnlyCommands(t *testing.T) {
	for _, id := range []string{"uname", "id"} {
		command, err := Build(id, 1, []string{})
		if err != nil {
			t.Fatal(err)
		}
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		started := 0
		outcome := Run(ctx, command, func(proof Started) error {
			if proof.PID <= 0 {
				t.Fatal("invalid pid")
			}
			started++
			return nil
		})
		cancel()
		if outcome.Status != "SUCCEEDED" || started != 1 || outcome.Output.Bytes == 0 {
			t.Fatalf("%s: %+v", id, outcome)
		}
	}
}

// TestLinuxRejectsExecutableSymlinks 验证被替换为软链接的执行项在创建进程前拒绝。
func TestLinuxRejectsExecutableSymlinks(t *testing.T) {
	link := filepath.Join(t.TempDir(), "uname")
	if err := os.Symlink("/usr/bin/uname", link); err != nil {
		t.Fatal(err)
	}
	if file, err := openExecutable(Command{ID: "uname", Path: link, Args: []string{}}); err == nil {
		file.Close()
		t.Fatal("symlink trusted")
	}
}

// TestLinuxTimeoutKillsProcessGroup 验证忽略 TERM 的受控子孙进程在五秒期限内一起终止。
func TestLinuxTimeoutKillsProcessGroup(t *testing.T) {
	pidFile := filepath.Join(t.TempDir(), "child.pid")
	cmd := fixtureCommand("group", pidFile)
	ctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
	defer cancel()
	startedAt := time.Now()
	outcome := executeAndWait(ctx, cmd, func(Started) error { return nil })
	if outcome.Status != "TIMED_OUT" || time.Since(startedAt) > 5300*time.Millisecond {
		t.Fatalf("termination failed %+v elapsed=%s", outcome, time.Since(startedAt))
	}
	encoded, err := os.ReadFile(pidFile)
	if err != nil {
		t.Fatal(err)
	}
	pid, err := strconv.Atoi(strings.TrimSpace(string(encoded)))
	if err != nil {
		t.Fatal(err)
	}
	stat, err := os.ReadFile(fmt.Sprintf("/proc/%d/stat", pid))
	if err == nil && !strings.Contains(string(stat), ") Z ") {
		t.Fatalf("child still live: %s", stat)
	}
}

// TestLinuxCancellationOnlyAfterTermination 验证明确取消需要真实进程回收，输出先完成脱敏。
func TestLinuxCancellationOnlyAfterTermination(t *testing.T) {
	cmd := fixtureCommand("sleep", "")
	ctx, cancel := context.WithCancel(context.Background())
	outcome := executeAndWait(ctx, cmd, func(Started) error { cancel(); return nil })
	if outcome.Status != "CANCELLED" || outcome.Started == nil || outcome.ExitCode == nil {
		t.Fatalf("cancel lacks proof: %+v", outcome)
	}
}

// TestLinuxOutputDrainNeverWaitsForPlatform 平台无读取者时仍排空超过十 MiB 的真实进程输出。
func TestLinuxOutputDrainNeverWaitsForPlatform(t *testing.T) {
	cmd := fixtureCommand("flood", "")
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	outcome := executeAndWait(ctx, cmd, func(Started) error { return nil })
	if outcome.Status != "SUCCEEDED" || outcome.Output.Received < 10*1024*1024 || outcome.Output.Bytes > OutputLimit || !outcome.Output.Truncated {
		t.Fatalf("drain failed: status=%s received=%d bytes=%d", outcome.Status, outcome.Output.Received, outcome.Output.Bytes)
	}
	for _, chunk := range outcome.Output.Chunks {
		if strings.Contains(chunk.Text, "fixture-secret") {
			t.Fatal("raw secret retained")
		}
	}
}

// fixtureCommand 仅测试调用内部生命周期，不把副作用或脚本放入生产命令目录。
func fixtureCommand(mode, pidFile string) *exec.Cmd {
	cmd := exec.Command(os.Args[0], "-test.run=^TestRunnerFixture$")
	cmd.Env = append(os.Environ(), "LISOPS_RUNNER_FIXTURE="+mode, "LISOPS_RUNNER_PID_FILE="+pidFile)
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	return cmd
}

// TestRunnerFixture 为进程组回归创建隔离进程，普通测试入口立即返回。
func TestRunnerFixture(t *testing.T) {
	mode := os.Getenv("LISOPS_RUNNER_FIXTURE")
	if mode == "" {
		return
	}
	if mode == "flood" {
		line := []byte("token=fixture-secret " + strings.Repeat("x", 1024) + "\n")
		for range 6000 {
			os.Stdout.Write(line)
			os.Stderr.Write(line)
		}
		os.Exit(0)
	}
	if mode == "group" {
		signal.Ignore(unix.SIGTERM)
		child := exec.Command(os.Args[0], "-test.run=^TestRunnerFixture$")
		child.Env = append(os.Environ(), "LISOPS_RUNNER_FIXTURE=child")
		child.Stdout, child.Stderr = os.Stdout, os.Stderr
		if err := child.Start(); err != nil {
			os.Exit(2)
		}
		if err := os.WriteFile(os.Getenv("LISOPS_RUNNER_PID_FILE"), []byte(strconv.Itoa(child.Process.Pid)), 0600); err != nil {
			os.Exit(3)
		}
	}
	if mode == "child" {
		signal.Ignore(unix.SIGTERM)
	}
	fmt.Print("password=fixture-secret\n")
	for {
		time.Sleep(time.Second)
	}
}
