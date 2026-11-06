# LisOps

LisOps 是一个基于 Java、Go 和 Python 的分布式 AI 运维平台，面向主机监控、探针管理、任务调度与智能故障诊断。

项目处于早期开发中，提供六项开发依赖、四个 Java 服务、Python 合成诊断服务、Go 主机探针与 Vue 管理界面。已实现登录、用户角色与主机资源授权、主机资产和分组、审计、探针注册、WSS 连接、心跳重连、主机指标查询、阈值告警、站内通知、受控只读诊断证据、受控任务和定时巡检。真实 AI 推理仍在开发。

## 本地运行

本地环境包含 PostgreSQL + pgvector、Redis、RabbitMQ、Nacos、VictoriaMetrics 和 MinIO。所有宿主端口仅绑定 `127.0.0.1`，凭证由初始化脚本随机生成。

需要 Linux 容器模式的 Docker Desktop、PowerShell 7、Git、Go 1.27.3、Python 3.12 和可用网络；Docker 资源至少为 4 CPU、14 GiB 内存，数据盘至少保留 64 GiB 空间。

```powershell
pwsh -File deploy/local/init-local.ps1
pwsh -File deploy/local/preflight-local.ps1
pwsh -File deploy/local/build-minio.ps1
pwsh -File deploy/local/start-local.ps1
```

MinIO 首次运行需要从锁定源码构建。完整端口、认证、诊断、停止恢复及隔离验证说明见[本地运行手册](deploy/local/README.md)。

## 服务基础

Java 角色提供健康、就绪、实例身份和 OpenAPI 导出；`lisops-common` 保存共同运行能力，`lisops-infrastructure` 保存共享项目适配和数据库迁移，各服务在自身 POM 中直接选择所需官方 starter 或 SDK。control-plane 提供身份、权限、资产、指标、告警、受控证据及任务计划管理，API gateway 转发浏览器业务并校验请求边界。agent-gateway 管理主动 WSS 连接、路由租约、类型化采集和任务执行消息；task-worker 持久接收任务事件并按权威许可派发。Python 通过 gRPC 返回确定的合成诊断结果，并提供 LangGraph 最小图验证。Go 探针支持 Linux amd64 和 Windows amd64 的主机采集，Vue 提供对应管理、监控和诊断页面。

浏览器通过 HttpOnly Cookie 登录，写操作使用会话绑定 CSRF 和精确 Origin 校验。动作权限与主机资源授权共同生效，管理员也须获得主机范围授权。主机建档保持“未注册”，注册凭证绑定单台主机、10 分钟有效且只能消费一次。探针通过 HTTPS 注册后保存独立身份，以 WSS 主动连接；只有首个有效心跳才确认在线。平台每 10 秒接收心跳，最后有效心跳达到 30 秒后判离线，支持身份轮换和吊销。Linux、Windows 支持 CPU、内存、磁盘、网络和运行时间采集；不支持的观测明确标为缺失。

主机指标默认每 15 秒采集。磁盘和网络只使用明确登记的有限别名，数值存于 VictoriaMetrics，PostgreSQL 保存无数值的接收身份及确认状态。平台精确读回后确认，查询和告警排除未确认点并在聚合前去重；图表保留缺口和质量标记。原始查询窗口为七天，30 天降采样尚未部署，物理回收遵循所部署 VM 版本的粒度。

阈值告警采用独立触发与恢复阈值，持续 180 秒触发、120 秒恢复；60 秒无数据单独记录。RabbitMQ outbox 与站内 inbox 提供可重试交付及逻辑通知去重。诊断接口统一校验当前用户和主机授权，可归档主机摘要、已确认指标、有限进程快照、指定自定义日志和实际平台变更。私有证据带哈希、来源与七天读取期限，浏览器通过受控接口读取。

运行业务进程前需要 JDK 21、Python 3.12.10、Node 24.15.0、npm 11.12.1 和 Go 1.27.3，具体入口与边界见各模块 README。Java 使用仓库内 Maven Wrapper；依赖版本通过各语言锁文件固定。

受控任务支持 Linux 探针上的 `uname`、`id` 固定只读目录，提交与独立审批分离。任务意图、消息投递、进程启动和最终结果分别留痕；重复投递复用原任务尝试，断线后从探针受保护账本重放输出与结果。输出先脱敏，双流共享 1 MiB 预算；支持取消和最多五分钟的执行期限。未知执行保留并发占位并要求人工复核，复核记录不会自动重跑。Windows 采集能力保留，执行任务明确拒绝。

定时巡检默认停用，使用受限的六字段 Quartz Cron、IANA 时区和固定 tzdb 版本，预览与实际触发共用解析器。计划变更撤销旧许可，触发保持原 UTC 时间并单独记录跳过和阻塞原因；过期补触发最多补十五分钟内最新一次，未终止执行重叠时跳过。任务与计划页面分别展示执行事实和调度事实。

部署依赖配置位于 `deploy/local/`；Java 进程配置由各角色的 `application.yaml` 导入共享模块中按用途拆分的配置，Python 配置见 `lisops-ai-service/README.md`。初始化产生的本地秘密只保存在被忽略的环境文件中，服务地址和秘密通过各用途的环境变量注入。公共模板不包含开发者环境的实际配置。

完整基础验证入口为 `pwsh -File scripts/verify-foundation.ps1 -ReportDirectory .build/foundation-report`。入口会创建干净的验证环境，运行构建、契约和真实依赖检查；需要专用 Docker 环境及额外的 Java 8/17 拒绝测试工具链，详见[验证说明](.github/workflows/README.md)。

## 规划功能

- AI 分析：通过 LangGraph 编排只读诊断工作流，生成带有证据来源的分析结果。
- 分布式运行：支持服务拆分、消息驱动和多实例部署。

## 总体架构

![LisOps 总体技术架构（规划）](docs/assets/ops-platform-architecture.png)

Go 探针主动建立 WSS 连接，上报主机数据并接收任务；Java 服务负责认证授权、业务管理、任务调度与连接管理；Python 服务通过 gRPC 提供 AI 诊断能力；Vue 3 前端提供统一操作界面。

主机时序指标存入 VictoriaMetrics，业务状态、无值接收台账与审计数据存入 PostgreSQL。RabbitMQ 用于告警通知及受控任务，Redis 用于缓存和连接路由，MinIO 用于私有诊断证据对象。

## 技术栈

| 领域 | 当前实现 | 使用边界与后续工作 |
| --- | --- | --- |
| Java 工程 | JDK 21、Maven Wrapper 3.9.11、Spring Boot 3.5.16、Spring MVC / WebFlux、Bean Validation | 四个运行角色直接声明官方 starter；三个普通共享库；Cloud 2025.0.0 / Alibaba 2025.0.0.0；业务服务使用 MVC / OpenFeign，浏览器网关使用 Gateway WebFlux / Reactor Netty，Nacos / LoadBalancer 提供发现和实例选择 |
| 认证授权 | Sa-Token 1.46.0、会话 Cookie、CSRF、服务端动作及主机授权 | 业务授权由 control-plane 裁决 |
| 数据访问 | PostgreSQL、Flyway、MyBatis-Plus 3.5.17、CosId 4.1.1 | 实体使用 BIGINT 雪花主键与逻辑关联，API 使用十进制字符串；官方 PostgreSQL 租约协调节点，保留事务、行锁和乐观锁边界 |
| 服务通信 | OpenFeign / LoadBalancer / OkHttp、Nacos Discovery Starter、gRPC Java 1.84.0 / Protobuf 4.35.1、WSS | 探针内部 HTTP 使用官方声明式客户端与发现；精确连接归属由业务核验；Java → Python 使用 gRPC，探针主动连接 WSS |
| 主机探针 | Go 1.27.3、coder/websocket 1.8.14、gopsutil/v4 4.26.9、sigs.k8s.io/json、x/sys | 官方系统采集与严格 JSON；平台适配保留身份、期限、口径、缺失质量和文件权限 |
| Python AI | Python 3.12、grpcio 1.84.0、Protobuf 7.36.2、LangGraph 1.2.16 | `grpc.aio` 与两节点合成图；Starlette / Uvicorn 探测，prometheus-client、OpenTelemetry SDK、python-json-logger；尚无真实模型诊断 |
| 管理界面 | Vue 3.5.44、TypeScript 5.9.3、Vite 8.3.5、Vue Router、Element Plus、ECharts、Ajv、VueUse | 页面通过领域 API 使用 Fetch；openapi-typescript 生成类型；会话为组合式单例，无共享服务端缓存 |
| 缓存与连接路由 | Redis、Spring Data Redis / Lettuce | 缓存、认证与路由租约共用 Spring 管理的单一连接工厂和字符串模板；键命名空间及 Lua 栅栏保留 |
| 消息 | RabbitMQ、Spring AMQP | 官方 RabbitTemplate 确认与监听容器；outbox / inbox 保留持久重试、去重和提交后 ACK |
| 指标与观测 | VictoriaMetrics、Actuator、Micrometer / Prometheus、OpenTelemetry | VM 保存主机时序值；Java HTTP / gRPC 与 Python 使用标准 SDK，默认没有外部 trace exporter |
| 证据对象 | MinIO Java SDK 8.5.17 | control-plane 统一管理一个 MinioClient；私有证据对象的权限与读取期限由业务接口核验 |
| 本地部署 | Docker Compose、PostgreSQL + pgvector、Redis、RabbitMQ、Nacos、VictoriaMetrics、MinIO | pgvector 环境已准备，向量检索业务尚未实现 |

版本以各模块 POM 和锁文件为准。后续框架接入需单独完成兼容性与行为验证；当前技术基线不代表所有依赖组合均已完成生产维护期评估。

## 模块职责

| 目录 | 职责 |
| --- | --- |
| `lisops-server` | Java 后端，包括四个运行角色、纯协议契约、共同运行库和共享基础设施适配库；[模块及依赖说明](lisops-server/README.md) |
| `lisops-agent` | HTTPS 注册、WSS 心跳、主机指标、持久补传、受控采集和 Linux 只读任务执行 |
| `lisops-ai-service` | Python gRPC 合成诊断和 LangGraph 最小图；后续接入真实诊断工作流 |
| `lisops-web` | 登录、资产、权限、审计、探针连接、指标图表、告警、证据、任务与巡检计划界面 |
| `contracts` | HTTP、WSS 和 gRPC 的跨语言协议 |
| `deploy` | 部署配置 |
| `scripts` | 契约生成、构建和架构边界检查等项目辅助脚本 |
| `lisops-tools` | 锁定官方 Gitleaks 等工程工具，工具依赖与探针运行依赖分离 |
| `tests` | 集成、端到端及性能测试与合成测试数据 |
