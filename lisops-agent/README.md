# lisops-agent

Go 探针工程。当前可构建并输出工程版本、Go 版本及 WSS 消息 schema 的校验值；尚未采集数据、建立连接或注册主机。

使用 Go 1.27.3，禁止构建时自动下载其他工具链：

```sh
GOTOOLCHAIN=local GOSUMDB=sum.golang.org go test ./...
GOTOOLCHAIN=local GOSUMDB=sum.golang.org go build ./cmd/lisops-agent
```

本工程目前仅使用 Go 标准库，无外部模块，因此无需 `go.sum`。消息模型由仓库根目录的 `python scripts/contracts-agent.py` 从 `contracts/agent/envelope-v1.schema.json` 生成；`--check` 验证生成结果未漂移。schema 校验值使用 LF 换行，避免跨平台 checkout 产生差异。模型只表示信封结构，后续 WSS 实现仍需类型分发、鉴权与完整运行时校验。
