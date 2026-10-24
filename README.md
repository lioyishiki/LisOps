# LisOps

LisOps 是一个基于 Java、Go 和 Python 的分布式 AI 运维平台，面向主机监控、探针管理、任务调度与智能故障诊断。

项目处于早期开发中，提供六项开发依赖、四个 Java 服务、Python 合成诊断服务、Go 工程入口与 Vue 管理界面。已实现登录、用户角色与主机资源授权、主机资产和分组、审计及一次性注册凭证；主机监控、真实探针接入、任务调度和真实 AI 推理仍在开发。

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

Java 角色提供健康、就绪、实例身份和 OpenAPI 导出；共享基础包括配置校验、数据库迁移、基础客户端、结构化日志及指标。control-plane 提供身份、权限与资产业务，API gateway 转发浏览器业务并校验请求边界。Python 通过 gRPC 返回确定的合成诊断结果，并提供 LangGraph 最小图验证。Go 当前输出工程和协议版本，Vue 提供身份与资产管理页面。

浏览器通过 HttpOnly Cookie 登录，写操作使用会话绑定 CSRF 和精确 Origin 校验。动作权限与主机资源授权共同生效，管理员也须获得主机范围授权。主机建档保持“未注册”，不会探测设备或将其显示为在线。注册凭证绑定单台主机、10 分钟有效、仅首次展示原文，后续查询只返回元数据；真实探针注册传输尚未实现。

运行业务进程前需要 JDK 21、Python 3.12.10、Node 24.15.0、npm 11.12.1 和 Go 1.27.3，具体入口与边界见各模块 README。Java 使用仓库内 Maven Wrapper；依赖版本通过各语言锁文件固定。

部署依赖配置位于 `deploy/local/`；Java 进程配置由各角色的 `application.yaml` 导入共享模块中按用途拆分的配置，Python 配置见 `lisops-ai-service/README.md`。初始化产生的本地秘密只保存在被忽略的环境文件中，服务地址和秘密通过各用途的环境变量注入。公共模板不包含开发者环境的实际配置。

完整基础验证入口为 `pwsh -File scripts/verify-foundation.ps1 -ReportDirectory .build/foundation-report`。入口会创建干净的验证环境，运行构建、契约和真实依赖检查；需要专用 Docker 环境及额外的 Java 8/17 拒绝测试工具链，详见[验证说明](.github/workflows/README.md)。

## 规划功能

- 主机监控：采集 CPU、内存、磁盘和网络指标，提供趋势查询与告警。
- 探针管理：管理主机接入、连接状态和探针身份。
- 任务调度：执行授权范围内的白名单任务，支持即时执行与定时调度。
- 运维诊断：汇集日志、进程和指标信息，辅助定位故障。
- AI 分析：通过 LangGraph 编排只读诊断工作流，生成带有证据来源的分析结果。
- 分布式运行：支持服务拆分、消息驱动和多实例部署。

## 总体架构

![LisOps 总体技术架构（规划）](docs/assets/ops-platform-architecture.png)

Go 探针主动建立 WSS 连接，上报主机数据并接收任务；Java 服务负责认证授权、业务管理、任务调度与连接管理；Python 服务通过 gRPC 提供 AI 诊断能力；Vue 3 前端提供统一操作界面。

主机时序指标计划存入 VictoriaMetrics，业务状态与审计数据存入 PostgreSQL。RabbitMQ 用于异步任务与消息传递，Redis 用于缓存和连接路由，MinIO 用于对象存储。

## 技术栈

| 领域 | 计划采用的技术 |
| --- | --- |
| 后端服务 | Java 21、Maven |
| 主机探针 | Go、WSS |
| AI 服务 | Python、LangGraph、gRPC |
| 管理界面 | Vue 3、TypeScript |
| 业务与向量数据 | PostgreSQL、pgvector |
| 时序指标 | VictoriaMetrics |
| 缓存与消息 | Redis、RabbitMQ |
| 服务注册与配置 | Nacos |
| 对象存储 | MinIO |
| 本地部署 | Docker Compose |

## 模块职责

| 目录 | 职责 |
| --- | --- |
| `lisops-server` | Java 后端，包括 API 网关、控制服务、探针网关、任务处理与共享契约 |
| `lisops-agent` | Go 工程入口和 WSS 消息模型；后续实现数据采集与受控任务执行 |
| `lisops-ai-service` | Python gRPC 合成诊断和 LangGraph 最小图；后续接入真实诊断工作流 |
| `lisops-web` | 登录、资产、分组、用户角色、资源授权、审计与注册凭证管理界面 |
| `contracts` | HTTP、WSS 和 gRPC 的跨语言协议 |
| `deploy` | 部署配置 |
| `scripts` | 项目辅助脚本 |
| `tests` | 集成、端到端及性能测试与合成测试数据 |
