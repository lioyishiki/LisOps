# lisops-agent

Go 主机探针，支持 Linux amd64 和 Windows amd64。通过一次性注册凭证交换独立身份，主动连接 Agent Gateway 的 WSS 服务，发送主机名、平台、版本和基础能力；处理无副作用的连通性探测。两种平台目前均只提供 `BASIC_INFO` 与 `HEARTBEAT`，不包含命令执行、终端、文件管理或 Docker 操作。

## 构建

使用 Go 1.27.3，禁止构建时自动更换工具链：

```sh
GOTOOLCHAIN=local GOSUMDB=sum.golang.org go test ./...
GOTOOLCHAIN=local go build -o lisops-agent ./cmd/lisops-agent
GOTOOLCHAIN=local go build -o lisops-agent-simulator ./cmd/lisops-agent-simulator
GOOS=linux GOARCH=amd64 CGO_ENABLED=0 GOTOOLCHAIN=local go build -o lisops-agent-linux-amd64 ./cmd/lisops-agent
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 GOTOOLCHAIN=local go build -o lisops-agent-windows-amd64.exe ./cmd/lisops-agent
```

PowerShell 使用 `$env:GOTOOLCHAIN='local'` 等语法设置当前进程环境变量。WebSocket 实现使用锁定版本的 `github.com/coder/websocket`；Windows 文件 ACL 使用 `golang.org/x/sys/windows`，依赖摘要保存在 `go.sum`。协议模型由仓库根目录的 `python scripts/contracts-agent.py` 生成，`--check` 检查 schema 与模型是否一致。

## 配置与启动

复制 `config/agent.example.json` 到受保护的运行目录，再替换 `<AGENT_GATEWAY_HOST>` 与已授权主机 ID；占位模板不能直接启动。配置为严格 JSON；未知字段、重复字段、明文地址、带身份的 URL、缺少必填字段均导致非零退出。路径相对于配置文件所在目录解析：

| 字段 | 用途 |
| --- | --- |
| `registrationUrl` | HTTPS 完整注册地址，路径必须为 `/agent/v1/register`。 |
| `gatewayUrl` | WSS 完整连接地址，路径必须为 `/agent/v1/connect`。 |
| `hostId`、`name` | 已授权主机 ID 与显示名称。 |
| `identityFile` | 独立身份的持久化文件，父目录需预先创建。 |
| `bootstrapTokenFile` | 初次注册读取的一次性凭证文件。已有身份时不再读取。 |
| `caFile` | 可选 PEM CA 文件；空字符串使用系统信任库。 |

`bootstrapTokenFile` 仅保存平台签发的完整凭证原文。先保护空文件和父目录，再写入凭证；不把凭证放进配置、命令行、URL 或日志。Linux 文件归运行账户所有，权限为 `0600` 或更严格。Windows 用同一运行账户执行 `tools/protect-secret-windows.ps1 -Path <空凭证文件路径>`，ACL 仅保留当前账户、Administrators 与 SYSTEM，然后安全写入凭证。

```sh
./lisops-agent -version
./lisops-agent -config /etc/lisops-agent/agent.json
```

也可使用 `LISOPS_AGENT_CONFIG` 环境变量指定配置路径。首次注册成功后，探针将身份写入同目录临时文件，限制权限、刷盘后原子替换目标文件。成功生成身份后应移除已消费的 bootstrap 文件。损坏或权限过宽的现有身份会拒绝启动；不会悄悄覆盖或重新注册。凭证轮换后，应通过受保护文件更新流程部署完整新身份，再重启探针。

TLS 始终验证信任链、有效期和主机名，最低 TLS 1.2，不提供跳过校验选项，也不跟随注册或握手重定向。诊断只输出固定错误代码，可区分 CA 不受信、过期证书和主机名错误。身份吊销后连接由服务端关闭，旧身份的重试仍会被服务端拒绝。

## 运行规则

收到鉴权成功的 `CONNECTION_READY` 后立即发送第一条心跳，之后固定每 10 秒一次。服务端有效心跳确认决定在线状态；WebSocket ping/pong 不代替业务心跳。连接内双方独立递增 sequence，接收 messageId 窗口最多保存 1024 项，拒绝重复、回退、跨 epoch 和未知消息。完整消息（含分片聚合后）上限 262144 字节，epoch/sequence 限于 `1..9007199254740991`。

连接中断后按 1、2、4、8 秒等基准退避，加入 jitter 并限制于 1–60 秒，建立新连接后重置。每个探针只有一个当前 socket；收到 SIGTERM、Ctrl+C 或 context 取消时中止等待并释放连接。服务端 30 秒没有确认合法心跳时，客户端也关闭旧连接后重新拨号。

Linux 可由 systemd 以专用账户运行控制台程序，设置 `ExecStart` 指向二进制与 `-config` 参数、`Restart=on-failure`，运行目录仅允许该账户和管理员写入。Windows 可由任务计划程序在启动时以专用账户运行，同一账户创建并读取身份文件；当前二进制是控制台程序，接入 Windows SCM 需外部服务封装。

## 模拟器与资源采样

`lisops-agent-simulator` 使用 `config/simulator.example.json` 指向恰好 10 份独立配置，每份配置有不同身份文件和对应一次性注册凭证。它使用真实 HTTPS/WSS 协议，不伪造在线状态。另启一个真实探针构成 11 个连接。Linux 运行器要求真实 Linux 主机；Windows 运行器用于原生 Windows 专项检查。

```sh
bash tools/baseline-linux.sh ./lisops-agent ./lisops-agent-simulator ./real.json ./simulators.json ./run-output baseline
bash tools/baseline-linux.sh ./lisops-agent ./lisops-agent-simulator ./real.json ./simulators.json ./stress-output stress-1hz
```

默认 baseline 为 30 分钟、10 秒心跳。独立 `stress-1hz` 配置为 10 分钟，仅模拟器改为每秒心跳；真实探针仍保持正式默认值。脚本最后可选参数用于明确缩短开发自检时长。Windows 对应入口为 `tools/baseline-windows.ps1`，参数为二进制路径、真实配置、模拟器清单和输出目录，可选择 `-Profile stress-1hz`。

运行器采样 CPU、RSS、Linux FD/Windows handles、活动 socket；模拟器记录每个连接的尝试数、错误数、已发送与已确认心跳数，结束时记录已停止连接。运行器回收其启动的进程并写 `cleanup.json`。这些是原始测量工具，不会把缺失测量或未确认心跳自动判为成功。输出目录和运行配置应保存在部署者私有目录，不提交到仓库。
