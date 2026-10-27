# contracts/agent

Go 探针与 Java 探针网关之间的 WSS JSON 消息契约。当前只实现基础信息、心跳和无副作用连通探测。

探针先通过 HTTPS `POST /agent/v1/register` 提交 `{hostId, bootstrapToken, name, platform, capabilities}`。`platform` 为 `linux-amd64` 或 `windows-amd64`，能力声明是最多 64 个大写标识符；平台只启用 `BASIC_INFO`、`HEARTBEAT` 交集。一次性注册凭证由主机管理 API 签发，有效期 600 秒；消费时再次检查签发者权限和主机授权。成功返回 `{agentId, credential, recoveryGeneration}`，原文仅返回一次。

探针主动连接 WSS `/agent/v1/connect`，通过 `Authorization: Bearer <credential>` 与 `X-Lisops-Agent-Id` 握手。身份不放在 URL。所有外部连接验证可信 CA、证书有效期与主机名，无跳过校验选项。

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

协议 schema 为 [envelope-v1.schema.json](envelope-v1.schema.json)，其中 `$defs` 定义每种 payload；[fixtures](fixtures/) 提供各类型示例。正式心跳间隔固定 10 秒，1 Hz 仅用于独立模拟器压测。握手、ping/pong、重复或无效心跳都不确认在线或续租；在线状态以平台收到有效心跳的时间为准。

Redis 只保存短期连接路由。注册、续租和释放均校验 epoch、connectionId 与恢复代际；过期路由不会被旧连接重建。探测通过当前路由转发到持有连接的实例，等待关联响应超时后释放资源。连接重建必须重新鉴权并申请新 epoch。身份吊销、轮换和恢复代际变化会使旧身份失效。

错误使用固定代码，身份原文不会进入响应诊断或日志。未实现的命令、PTY、文件和 Docker 消息均拒绝。
