# contracts/agent

Go 探针与 Java 探针网关之间的 WSS JSON 消息契约，覆盖基础信息、心跳、连通探测、主机指标和类型化只读诊断。

探针先通过 HTTPS `POST /agent/v1/register` 提交 `{hostId, bootstrapToken, name, platform, capabilities}`。`platform` 为 `linux-amd64` 或 `windows-amd64`，能力声明是最多 64 个大写标识符；平台启用已实现的 `BASIC_INFO`、`HEARTBEAT`、`METRICS`、`PROCESS_SNAPSHOT`、`LOG_WINDOW` 交集，日志还需要本地来源配置。一次性注册凭证由主机管理 API 签发，有效期 600 秒；消费时再次检查签发者权限和主机授权。成功返回 `{agentId, credential, recoveryGeneration}`，原文仅返回一次。

探针主动连接 WSS `/agent/v1/connect`，通过 `Authorization: Bearer <credential>` 与 `X-Lisops-Agent-Id` 握手。身份不放在 URL。所有外部连接验证可信 CA、证书有效期与主机名，无跳过校验选项。

主机、探针和授权用户的实体 ID 都是 `1` 至 `9223372036854775807` 的规范十进制字符串，不能以 JSON 数值、UUID、前导零或科学计数表示。注册和连接身份遵循相同边界。`sampleId`、`spoolGeneration` 和诊断 `correlationId` 继续使用随机 UUID，不能用实体 ID 替代。

每条 JSON 消息恰有以下九个字段，均不可省略：

| 字段 | 约束 |
| --- | --- |
| `protocolVersion` | 整数 `1` |
| `messageId` | 当前连接内唯一，1–128 字符 |
| `agentId` | 与已鉴权身份一致 |
| `connectionEpoch` | Control Plane 唯一 PostgreSQL allocator 分配的正整数 |
| `sequence` | 当前 epoch、当前发送方向严格递增的正整数 |
| `correlationId` | 关联请求的 `messageId`，无关联时为 `null` |
| `type` | 下表中的已实现类型 |
| `sentAt` | UTC RFC3339，以 `Z` 结尾 |
| `payload` | 类型对应的封闭对象 |

epoch 和 sequence 上限均为 `9007199254740991`。拒绝浮点、溢出、重复 JSON 键、未知版本和字段。完整 UTF-8 消息最大 262144 字节，分片累积计算。消息 ID 去重窗口为当前连接最近 1024 条；序列检查持续覆盖整个连接，因此移出去重窗口的旧消息也不能再次执行。

| 方向 / 类型 | payload |
| --- | --- |
| 网关 → 探针 `CONNECTION_READY` | `{heartbeatSeconds:10, recoveryGeneration}` |
| 探针 → 网关 `HEARTBEAT` | `{platform, hostname, agentVersion, capabilities}` |
| 网关 → 探针 `HEARTBEAT_ACK` | `{receivedAt}`，关联心跳消息 |
| 网关 → 探针 `PROBE_REQUEST` | `{nonce}` |
| 探针 → 网关 `PROBE_RESPONSE` | `{nonce, platform, hostname, agentVersion, capabilities}`，关联探测请求 |
| 探针 → 网关 `METRICS_BATCH` | `{samples}`，固定目录、明确维度、稳定 sampleId 与整数毫秒 |
| 网关 → 探针 `METRICS_ACK` | `{points:[{sampleId,status,reason}]}`，只有 STORED 代表已提交确认 |
| 探针 → 网关 `METRICS_DISCARD` | 精确点清单、持久 spoolGeneration/lossSeq、原因和不完整状态 |
| 网关 → 探针 `METRICS_DISCARD_ACK` | `{spoolGeneration,lossSeq}`，只确认摘要接收 |
| 网关 → 探针 `EVIDENCE_REQUEST` | 可信 host/agent/epoch、类型、十秒内 deadline、授权快照及有限参数 |
| 探针 → 网关 `EVIDENCE_RESPONSE` | 来源、状态、时间、质量与受限内容，关联当前请求 |
| 网关 → 探针 `TASK_DISPATCH` | taskId、attempt、hostId、固定目录、argv、命令摘要、截止与恢复代际 |
| 网关 → 探针 `TASK_CANCEL` | taskId、attempt、命令摘要；请求取消不等于已终止 |
| 探针 → 网关 `TASK_ACK` | STARTED或REJECTED；STARTED必须包含真实PID及开始时间 |
| 探针 → 网关 `TASK_OUTPUT` | 稳定输出索引、stdout/stderr、先脱敏后持久化的受限文本 |
| 探针 → 网关 `TASK_RESULT` | 终态、退出码、人工复核、截断和完整输出的块数/字节数/摘要 |
| 网关 → 探针 `TASK_RESULT_ACK` | 控制面持久核对完整输出和结果后返回原执行身份及输出摘要 |

任务合同见 [task-v1.schema.json](task-v1.schema.json)。命令摘要为 UTF-8 编码的 `commandId + "\n1\n" + args.join("\n")` 的 SHA-256 小写十六进制。派发和取消的 correlationId 为 null，任务上报及最终确认必须非空；账本重放可使用稳定的 `taskId:attempt` 关联，无须依赖已经消失的旧连接消息。每次上报仍须通过当前连接身份验证。单块输出最多16384 UTF-8字节，完整输出最多1024块且双流合计不超过1048576字节；摘要按索引顺序拼接文本原始UTF-8字节计算。缺块、冲突、摘要不匹配及持久提交失败均不发送最终确认。

指标载荷见 [metrics-v1.schema.json](metrics-v1.schema.json)，只读诊断见 [evidence-v1.schema.json](evidence-v1.schema.json)。点身份使用可信 canonical labels 和 UTC 毫秒，sampleId、单位及连接序号不成为时序标签。心跳与指标存储等待隔离。进程只采集批准的七个字段，日志只读已登记文件；无任意命令或路径入口。`fixtures/` 是合成协议样例，不代表真实主机证据或运行结果。

Schema 描述合法生产消息。缺失或额外字段、歧义 JSON、非法类型及传输预算越界会整帧拒绝；结构完整且名称有界的指标点，由控制面逐点校验目录、维度归属、登记映射、数值域及时间。业务非法点独立返回 REJECTED，其他点继续处理；存储暂不可确认的点返回 RETRY，批次可以部分成功。

指标原始内容按完整有限浮点值计算摘要，同一点不同原值仍判定内容冲突。存储核对另外使用 VictoriaMetrics v1.154.1 的单值十进制转换摘要，允许该版本固有的编码精度损失。实际返回与该表示不同的物理值仍报 `STORAGE_CONFLICT`；同系列极端动态范围导致公共块缩放额外丢失精度时也会明确失败，不能作为任意双精度数的无损存储使用。旧接收记录缺少存储摘要时，必须由相同原始内容重传补齐；绑定后不能替换或清空，原始身份与内容摘要始终不可变，不能推测原值或恢复已终结记录。

协议 schema 为 [envelope-v1.schema.json](envelope-v1.schema.json)，其中 `$defs` 定义每种 payload；[fixtures](fixtures/) 提供各类型示例。正式心跳间隔固定 10 秒，1 Hz 仅用于独立模拟器压测。握手、ping/pong、重复或无效心跳都不确认在线或续租；在线状态以平台收到有效心跳的时间为准。

Redis 只保存短期连接路由。注册、续租和释放均校验 epoch、connectionId 与恢复代际；过期路由不会被旧连接重建。探测通过当前路由转发到持有连接的实例，等待关联响应超时后释放资源。连接重建必须重新鉴权并申请新 epoch。身份吊销、轮换和恢复代际变化会使旧身份失效。

错误使用固定代码，身份原文不会进入响应诊断或日志。未实现的命令、PTY、文件和 Docker 消息均拒绝。
