# lisops-agent

Go 主机探针，支持 Linux amd64 和 Windows amd64。通过一次性注册凭证交换独立身份，主动连接 Agent Gateway 的 WSS 服务，提供心跳、基础信息、十五秒主机指标与按需只读进程快照。仅当管理员显式登记日志 source 时提供受限日志窗口。Linux 支持目录内的受控只读任务；Windows 明确拒绝执行。当前不提供任意 shell、终端、文件管理或 Docker 操作。

## 包职责

`cmd/` 负责正式探针与模拟器入口；`internal/connection` 管理会话、重连和消息关联；`internal/protocol` 持有协议校验与类型化回执；`internal/metrics` 管理采样、持久缓冲及补传；`internal/evidence` 提供受控证据采集。`internal/execution` 管理执行账本、幂等及跨连接生命周期，`internal/runner` 管理可信进程、输出预算和进程组清理，`internal/redaction` 统一日志与执行输出的脱敏规则。`internal/hostsource` 固定本机系统接口来源，防止环境变量把统计库重定向到其他 proc/sys 树。`internal/identity` 管理身份内容，`internal/securefile` 统一受保护文件读取、平台权限、原子替换及遗留项清理，供身份、缓冲和执行账本复用。

系统 CPU、物理内存、磁盘 total/used、Linux 网络累计量及进程 CPU/RSS 复用 `gopsutil/v4 v4.26.9`；Linux 时钟频率复用 `go-sysconf`。项目适配层负责登记身份、采样口径、单飞、期限和缺失质量。严格 JSON 复用 `sigs.k8s.io/json` 的精确字段、重复字段及未知字段检查，并补充 UTF-8 拒绝、深度 32 和单值门禁；固定版本与摘要保存在 `go.mod` / `go.sum`。协议源仍由 `contracts/agent` 管理，连接与业务代码复用协议层已验证的回执模型。

## 构建

使用 Go 1.27.3，禁止构建时自动更换工具链：

```sh
GOTOOLCHAIN=local GOSUMDB=sum.golang.org go test ./...
GOTOOLCHAIN=local go build -o lisops-agent ./cmd/lisops-agent
GOTOOLCHAIN=local go build -o lisops-agent-simulator ./cmd/lisops-agent-simulator
GOOS=linux GOARCH=amd64 CGO_ENABLED=0 GOTOOLCHAIN=local go build -o lisops-agent-linux-amd64 ./cmd/lisops-agent
GOOS=windows GOARCH=amd64 CGO_ENABLED=0 GOTOOLCHAIN=local go build -o lisops-agent-windows-amd64.exe ./cmd/lisops-agent
```

PowerShell 使用 `$env:GOTOOLCHAIN='local'` 等语法设置当前进程环境变量。WebSocket 实现使用锁定版本的 `github.com/coder/websocket`；Windows 文件 ACL 与必要的原生身份检查使用 `golang.org/x/sys/windows`，依赖摘要保存在 `go.sum`。协议模型由仓库根目录的 `python scripts/contracts-agent.py` 生成，`--check` 检查 schema 与模型是否一致。

## 依赖边界检查

官方 depguard v2.3.0 通过 Go `tool` 声明锁定；在本模块目录执行：

```sh
GOTOOLCHAIN=local go tool depguard -test=false ./cmd/... ./internal/...
```

`.depguard.json` 限制基础包向业务包反向依赖，固定协议、身份、采集和会话的允许依赖，并限制 WebSocket、严格 JSON 与系统采集库的能力所有者。PowerShell 脚本同时检查 Linux/Windows amd64 的实际源码，并要求故意违规的测试夹具被拒绝：

```powershell
$env:GOTOOLCHAIN='local'
./tools/check-dependencies.ps1
```

## 配置与启动

复制 `config/agent.example.json` 到受保护的运行目录，再替换 `<AGENT_GATEWAY_HOST>` 与已授权主机 ID；占位模板不能直接启动。配置为严格 JSON；未知字段、重复字段、明文地址、带身份的 URL、缺少必填字段均导致非零退出。路径相对于配置文件所在目录解析：

| 字段 | 用途 |
| --- | --- |
| `registrationUrl` | HTTPS 完整注册地址，路径必须为 `/agent/v1/register`。 |
| `gatewayUrl` | WSS 完整连接地址，路径必须为 `/agent/v1/connect`。 |
| `hostId`、`name` | 已授权主机的正 int64 十进制字符串与显示名称；前导零、浮点数、UUID 和越界 ID 会被拒绝。 |
| `identityFile` | 独立身份的持久化文件，父目录需预先创建。 |
| `bootstrapTokenFile` | 初次注册读取的一次性凭证文件。已有身份时不再读取。 |
| `caFile` | 可选 PEM CA 文件；空字符串使用系统信任库。 |
| `metrics.spoolDirectory` | 私有持久缓冲目录；空值使用身份文件旁 `lisops-spool/<身份文件名>.spool`，不同身份不能共用。 |
| `metrics.mounts` | 有限 `{alias,path,deviceIdentity}` 登记；空数组不采集磁盘，未知/变化设备不继续采集。 |
| `metrics.networks` | 有限 `{alias,interfaces,interfaceIdentities}` 登记；接口名对应预登记小写 MAC，仅合并批准接口，空数组不枚举网络接口。 |
| `logSources` | 有限 `{sourceId,directory,file}`，每个 source 绑定自定义目录中的单个固定文件；默认空数组。 |

`bootstrapTokenFile` 仅保存平台签发的完整凭证原文。先保护空文件和父目录，再写入凭证；不把凭证放进配置、命令行、URL 或日志。Linux 文件归运行账户所有，权限为 `0600` 或更严格。Windows 用同一运行账户执行 `tools/protect-secret-windows.ps1 -Path <空凭证文件路径>`，ACL 仅保留当前账户、Administrators 与 SYSTEM，然后安全写入凭证。

当前版本使用雪花实体身份及 `lisreg2`、`lisagent2` 凭据。服务端应启用未写业务数据的新 schema；含业务记录的旧 schema 会被迁移明确拒绝，原数据不会自动删除。探针须使用平台新签发的身份与独立缓冲目录。主机、探针和用户 ID 在数据库使用 `bigint`，接口始终以十进制字符串传输；sampleId、spoolGeneration 与证据 correlationId 继续使用随机 UUID。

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

## 指标与只读证据

正式探针每十五秒采样，各来源独立单飞、最多两秒，整轮最多十秒；首次 CPU 样本、计数回退及不支持项使用明确 `UNAVAILABLE`。Linux 与 Windows 的 CPU、内存和磁盘原始统计复用 gopsutil，继续按项目定义计算 CPU 差分、内存 total-available、磁盘 used/total 和网络单调速率；Windows 不伪造 Linux load、swap 或 inode 数值。Linux load 保留逐字段缺值读取，uptime 保留小数秒；Windows uptime 保留毫秒精度，因为库的统一接口会整组回退或舍入。Linux 仍要求内核原生 MemAvailable，拒绝估算替代；挂载、接口和卷身份门禁继续使用只读原生接口。Windows 另用 x/sys 读取调用账户配额下的磁盘 available；库的 Free 仅表示卷总空闲。Windows 网络也保持逐登记接口读取，因为库会查询全部接口并可能被无关接口故障中断；Linux 网络累计量使用库，输出集合仍受登记限制。目录含二十二种指标语义；真实系列数按登记映射计算，最多二百条，容量模拟器的二十条画像单独固定。

挂载别名、网络别名和 sourceId 使用 `[a-z][a-z0-9_]{0,63}`。Linux 磁盘 `deviceIdentity` 使用实际 `major:minor`；Windows 使用八位大写十六进制卷序列号。网络 `interfaceIdentities` 逐个绑定接口名与小写 MAC，例如 `{"eth0":"02:00:00:00:00:01"}` 只说明配置结构，不能直接当作实际设备身份。管理员须先在平台为相同主机/探针登记别名与身份，再将映射部署到本地配置。探针不自动将任意目录或接口加入指标标签，映射变化时返回 `UNAVAILABLE/MAPPING_CHANGED`。示例中的空映射须按部署需求填写，不能用模拟值代替实际设备身份。

指标在当前身份专属缓冲中刷盘后上传，稳定 sampleId 与逻辑点键不包含连接 epoch。正常逐点 `STORED`、永久 `REJECTED` 和明确 `UNAVAILABLE` 才移除对应 payload，`RETRY` 或丢失 ack 继续保留。缓冲预算二十 MiB，其中摘要最多一 MiB，并预留五百一十二 KiB 临时写和目录开销；同时核算逻辑长度、OS 文件 allocation、真实分配单元和每文件四 KiB 元数据余量，不单按 JSON 长度计费。支持的文件系统分配单元为四至六十四 KiB，无法核算或超范围时明确拒绝；这份预算不承诺所有文件系统、快照或后台元数据开销的通用物理磁盘绝对上限。较大的分配单元会降低可容纳点数，部署时须核对实际成本。指标点最长十分钟，触限丢最旧点并持久记录精确身份摘要，摘要最长二十四小时；摘要缺失另报 `SUMMARY_INCOMPLETE`，摘要回执不能当作指标成功。后台完成采集、刷盘、到期与回执持久化，网络线程只读内存发送视图，补传和证据不会同步阻塞心跳。五分钟离线未触限时可补传，吞吐与追赶耗时仍取决于服务端和部署资源。

进程证据仅返回 pid、ppid、短名称、整机归一化 CPU%、RSS、状态和启动时间。整批共享默认五百毫秒双样本窗口（允许二百五十至一千毫秒），按 CPU 降序与 PID 稳定排序，最多一百进程。缺少样本、PID 复用、新建/退出或权限不足保留 null CPU 与质量原因，不读取命令行、环境变量、cwd 或完整可执行路径。gopsutil 的 Linux Name/Status 可能补读命令行，Windows Name 会读取完整可执行路径，因此不使用这些 API；短名称、状态和未舍入启动身份保留最小平台适配。Linux 枚举、父 PID、CPU/RSS 读取及 Windows CPU/RSS 读取均复用库，仍在整批共享窗口内完成。

缓冲继续使用受保护 JSON 文件：单文件 KV 删除后可能保留文件高水位，压缩又需要临时副本。在证明这些实际分配与存量迁移仍满足现有二十 MiB 预算之前，不切换存储引擎。

持久缓冲年龄使用操作系统启动身份和包含休眠的 uptime：Linux 为内核 boot_id/CLOCK_BOOTTIME，Windows 为启动 GUID/GetTickCount64。同一次系统启动内，进程重启与系统时间回拨都不会延长指标或摘要 TTL。若操作系统重启、uptime 回退或旧记录缺少可信时钟锚点，年龄不能证明，探针会保守提前淘汰旧 payload 并生成精确 `TTL_EXPIRED` 摘要；旧摘要转为可见的 `SUMMARY_INCOMPLETE`。原 collectedAt 和 value 不会被改写。时钟来源不可读时明确停止缓冲操作，不退回墙上时钟。

日志只读取管理员批准的一处自定义文件，不接受客户端路径，不自动扫描全机日志。行首时间解析器固定为 UTC RFC3339；无法解析的行仅计数，不发送原文。每次窗口最多十五分钟、二百行，脱敏后的 JSON 内容最多六十四 KiB，扫描原文最多四 MiB；超限返回截断或明确拒绝。安全句柄拒绝路径穿越、符号链接、Windows 重解析点、多硬链接及读取中身份变化；不提升操作系统权限。凭据键、Bearer、带口令 URI 和跨行私钥在编码前脱敏。每个主机和用户每分钟最多六次、同一主机最多一个在途采集，当前身份/epoch/授权上下文/deadline均会再次校验。

## 受控只读任务

Linux 探针声明 `TASK_EXECUTION` 能力，目录版本固定为 1，每探针最多一个执行进程组。当前仅允许以下固定目录；参数只能为空数组或表中单个选项，不接受远端路径、脚本文本、shell 拼接和额外选项。

| 命令 | 固定可执行文件 | 单个允许选项 |
| --- | --- | --- |
| `uname` | `/usr/bin/uname` | `-a`、`-s`、`-r`、`-m` |
| `id` | `/usr/bin/id` | `-u`、`-g`、`-G` |

执行前通过 `openat2` 拒绝软链接与魔术链接，验证 root 拥有的目录和普通 ELF 不能被组或其他用户写入；拒绝 set-id 文件。随后使用固定已打开文件描述符启动同一 inode，封闭检查后替换路径的竞态。环境固定为 `LANG=C` 与 `LC_ALL=C`，工作目录固定为 `/`，参数交给 `os/exec` 独立传递。运行环境需要支持 `openat2` 的 Linux 内核及可用的 `/proc/self/fd`，检查不支持时明确拒绝，不降级为不安全执行。

实际进程创建后先持久化 PID 和开始时间，才发送 `TASK_ACK/STARTED`。最长执行期限为五分钟，取消与到期对独立进程组先发送 TERM，最多四秒后发送 KILL，并等进程回收后形成终止结果。WSS 中断不丢失执行所有权，进程继续受同一客户端生命周期和 deadline 管理；探针退出时取消并等待清理。

stdout 与 stderr 共用一 MiB 持久输出预算；逐行跨写入脱敏，单行最多六十四 KiB，超长或二进制内容使该输出流的剩余内容保守隐藏，避免秘密状态丢失后泄露原文。超预算继续排空管道，避免子进程阻塞。脱敏结果按最多十六 KiB 的 UTF-8 分块回传，最终元数据含块数、总字节和按序文本 SHA-256；控制面持久校验后发送 `TASK_RESULT_ACK`。确认之前保留全部分块，断线后重放原结果；不会把发送成功或收到任务当作已经执行成功。

身份文件旁的 `lisops-execution/<身份文件名>.ledger` 保存受保护原子账项，使用操作系统排他锁防止多个进程共用。`taskId/attempt` 相同而命令摘要不同的派发会被拒绝，已完成同次执行仅重放，不再启动进程。账本最多四千零九十六项、六十四 MiB JSON 内容，触限明确拒绝新任务；不会静默淘汰未确认结果。恢复发现预留或运行中的未知窗口时保留 PID 证据、要求人工复核并阻止新执行，避免残留进程重叠；这类记录不能靠确认结果或删除文件来证明此前未执行。Windows 继续采集与心跳，但所有执行请求返回 `EXECUTION_PLATFORM_UNSUPPORTED`。

## 模拟器与资源采样

`lisops-agent-simulator` 使用 `config/simulator.example.json` 指向恰好 10 份独立配置，每份配置有不同身份文件和对应一次性注册凭证。它使用真实 HTTPS/WSS 协议，不伪造在线状态。另启一个真实探针构成 11 个连接。Linux 运行器要求真实 Linux 主机；Windows 运行器用于原生 Windows 专项检查。

```sh
bash tools/baseline-linux.sh ./lisops-agent ./lisops-agent-simulator ./real.json ./simulators.json ./run-output baseline
bash tools/baseline-linux.sh ./lisops-agent ./lisops-agent-simulator ./real.json ./simulators.json ./stress-output stress-1hz
```

默认 baseline 为 30 分钟、10 秒心跳。独立 `stress-1hz` 配置为 10 分钟，仅模拟器改为每秒心跳；真实探针仍保持正式默认值。脚本最后可选参数用于明确缩短开发自检时长。Windows 对应入口为 `tools/baseline-windows.ps1`，参数为二进制路径、真实配置、模拟器清单和输出目录，可选择 `-Profile stress-1hz`。

显式指标模拟画像使用 `./lisops-agent-simulator -configs <清单路径> -profile metrics-fixture -duration 60m`，每个模拟身份每十五秒固定生成二十条合法模拟系列（`mount=root`、`device=aggregate` 仍须预登记），经过真实注册/WSS/持久缓冲通道。该画像不读取本机作为十台独立主机的事实，也不替代一个真实 Linux 探针或 Windows 采集对照。默认 baseline 和 stress 仅运行连接能力，不上传模拟指标。

运行器采样 CPU、RSS、Linux FD/Windows handles、活动 socket；模拟器记录每个连接的尝试数、错误数、已发送与已确认心跳数，结束时记录已停止连接。运行器回收其启动的进程并写 `cleanup.json`。这些是原始测量工具，不会把缺失测量或未确认心跳自动判为成功。输出目录和运行配置应保存在部署者私有目录，不提交到仓库。
