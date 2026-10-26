// lisops-agent 通过受保护的本机配置启动探针，注册身份并维持加密连接。
package main

import (
	"context"
	"encoding/json"
	"flag"
	"log/slog"
	"os"
	"os/signal"
	"runtime"
	"syscall"

	"github.com/lioyishiki/LisOps/lisops-agent/internal/agent"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/config"
	"github.com/lioyishiki/LisOps/lisops-agent/internal/protocol"
)

// main 探针进程入口，统一创建结构化日志并把启动失败转换为非零退出码。
func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stderr, nil))
	if err := run(logger); err != nil {
		logger.Error("agent startup failed", "code", err.Error())
		os.Exit(1)
	}
}

// run 解析配置或版本参数，并用进程退出信号取消探针的注册、连接和重试。
func run(logger *slog.Logger) error {
	configurationPath := flag.String("config", os.Getenv("LISOPS_AGENT_CONFIG"), "agent JSON configuration path")
	showVersion := flag.Bool("version", false, "print version and exit")
	flag.Parse()
	if *showVersion {
		return printVersion()
	}
	configuration, err := config.Load(*configurationPath)
	if err != nil {
		return err
	}
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	return agent.Run(ctx, configuration, logger)
}

// printVersion 输出构建版本及协议指纹，供部署前核对二进制与共享契约是否一致。
func printVersion() error {
	version := struct {
		Name            string `json:"name"`
		Version         string `json:"version"`
		GoVersion       string `json:"goVersion"`
		ProtocolVersion int    `json:"protocolVersion"`
		SchemaSHA256    string `json:"schemaSha256"`
		Transport       string `json:"transport"`
	}{"lisops-agent", agent.Version, runtime.Version(), protocol.Version, protocol.SchemaSHA256, "WSS"}
	return json.NewEncoder(os.Stdout).Encode(version)
}
