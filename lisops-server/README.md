# lisops-server

Java 21、Maven Wrapper 3.9.11 后端工程。四个角色分别打包、运行和停止；control-plane 提供身份授权、资产分组、审计、探针身份和在线状态、指标确认查询、阈值告警和只读证据归档；agent gateway 负责受身份和代次保护的 WSS，API gateway 提供受控浏览器转发。任务调度尚未实现。

## 模块与依赖

| 模块 | 职责 |
| --- | --- |
| `lisops-shared-contracts` | protobuf / gRPC 生成类型、实体身份值对象、OpenAPI 与协议指纹；不包含 Spring 或基础设施客户端 |
| `lisops-common` | 共同运行配置、HTTP、观测、健康聚合和无设施安全边界，依赖纯契约；普通共享库 |
| `lisops-infrastructure` | 服务发现、Redis、消息、数据库及浏览器安全的项目适配和迁移资源；普通共享库 |
| `lisops-api-gateway` | 浏览器入口校验与 HTTP 业务转发 |
| `lisops-control-plane` | 身份、主机、探针、指标、告警及证据业务裁决 |
| `lisops-agent-gateway` | WSS 身份、连接代次、租约、上报与采集请求路由 |
| `lisops-task-worker` | 独立进程与基础探测；业务任务消费和执行待实现 |

后端共七个子模块：四个运行角色和三个共享库。依赖方向为运行角色 → `lisops-infrastructure` → `lisops-common` → `lisops-shared-contracts`，共享库不反向依赖业务角色。运行角色之间通过协议交互，不互相依赖业务实现。

各角色在自身 POM 中直接声明实际使用的官方 starter 或 SDK，由 Spring Boot / Spring Cloud 的官方自动配置管理通用设施。`lisops-common` 和 `lisops-infrastructure` 不提供自定义 starter 或 `AutoConfiguration.imports`；角色通过显式 `@Import` 选择普通配置类，只扫描自己的业务包。基础设施库的设施依赖声明为 optional，不会因引用该库而把全部客户端带入运行角色。

| 角色 | 显式选择的设施 |
| --- | --- |
| API gateway | Nacos、LoadBalancer、Redis、Gateway WebFlux / Reactor Netty |
| agent gateway | Nacos、OpenFeign / LoadBalancer、Redis、WebSocket |
| control-plane | Nacos、OpenFeign / LoadBalancer、Redis、AMQP、MyBatis-Plus / Flyway、Sa-Token、gRPC、MinIO SDK |
| task-worker | Nacos、OpenFeign / LoadBalancer、AMQP、MyBatis-Plus / Flyway |

两个 gateway 的运行依赖不包含 JDBC、Flyway、AMQP、MinIO 或 AI gRPC 传输客户端。

AI gRPC、VictoriaMetrics 和 MinIO 仅由 control-plane 使用，代码分别放在其 `infrastructure.ai`、`infrastructure.timeseries`、`infrastructure.storage` 包中。MinIO 使用一个由 Spring 管理的 `MinioClient`，基础存取探测和证据存储共同复用；证据私有桶、哈希、读取期限及权限仍由业务层校验。

主机资产模块已按业务内分层：

```text
io.lisops.controlplane.hosts
├── controller       HTTP 参数与响应
├── service          HostService / HostGroupService / HostGrantService 接口
│   └── impl         业务授权、事务与用例编排
├── repository       持久化结果与业务视图适配
├── mapper           MyBatis 参数化映射
├── entity           真实数据库行映射
├── dto              请求、响应和查询条件
└── validation       主机地址与分页规则
```

身份、主机、审计、注册、探针、指标、告警和证据均按各自业务分层。控制器通过服务接口进入业务，仓储通过业务内 mapper 执行参数化持久化；仓储不反向依赖控制器或服务实现，跨业务调用使用服务接口。DTO 不充当持久化实体。恢复 CLI 复用 MyBatis 审计映射，并保留由调用方提交的原生单连接恢复事务。ArchUnit 固定业务分层边界，Maven Enforcer 防止契约模块引入基础设施依赖。

## 实际框架

运行框架为 Spring Boot 3.5.16 / Validation，业务服务使用 Spring MVC，浏览器网关使用 WebFlux，身份使用 Sa-Token 1.46.0，数据库变更使用 Flyway。MyBatis-Plus 3.5.17 提供分页、乐观锁和业务 mapper 装配；保留需要行锁、条件更新及 PostgreSQL 特性的显式参数化 SQL。Spring Cloud 2025.0.0 / Alibaba 2025.0.0.0 管理兼容版本；探针内部 HTTP 已使用 OpenFeign 4.3.0 与 LoadBalancer，浏览器网关使用 Spring Cloud Gateway Server WebFlux 的官方路由、响应式负载均衡及 Reactor Netty 代理链。网关不装载 Servlet 会话组件，浏览器身份、CSRF 和业务权限由控制面核验。

探针身份、连接、指标、探测和证据 HTTP 调用使用 OpenFeign + 官方 LoadBalancer + Feign OkHttp；连接归属转发使用发现后核验的精确实例 URI。Nacos 官方 starter 负责自动注册、发现与注销，项目仅保留环境/角色白名单及就绪适配。AI 调用使用 grpc-java 1.84.0 / Protobuf 4.35.1。所有内部 Feign 禁止自动重试与重定向，保留业务独立总期限、响应字节上限、服务身份与追踪传播。缓存、认证与租约共用由 Spring 管理的单一 Spring Data Redis / Lettuce 工厂和字符串模板，业务适配不关闭共享资源，消息链路使用 Spring AMQP 官方模板与监听容器，证据对象使用 MinIO SDK。Actuator / Micrometer 提供进程观测；HTTP 与 AI RPC 已共用真实 OpenTelemetry SDK 与官方传播；默认未配置外部 exporter。

浏览器运行会话由 Sa-Token 的 Token-Session、活动期限和退出机制统一管理，空闲 30 分钟或绝对 8 小时后失效。浏览器随机令牌先转为 SHA-256 指纹再交给框架，Redis 的键和值均不保存原始令牌。PostgreSQL 会话登记继续负责持久撤销及用户、认证版本和恢复代际核验，认证依赖不可读时拒绝访问。

## 构建与运行

```shell
./mvnw clean verify
```

Windows使用 `mvnw.cmd`。集成验证使用 `./mvnw -Pintegration verify`，必须准备独立基础设施并注入所有测试环境变量，缺项会失败。

每个角色通过 `java -jar lisops-<role>/target/lisops-<role>-0.1.0-SNAPSHOT.jar` 启动。配置按运行、数据库、AI、日志、浏览器、恢复信任和首次管理员职责拆分并跟随所属模块存放，各角色的 `application.yaml` 只导入实际选择设施的资源。仓库中只有环境变量引用；实际端点和秘密由运行环境注入。

| 环境变量 | 用途 |
| --- | --- |
| `LISOPS_INSTANCE_ID` | 每个运行实例唯一身份 |
| `LISOPS_ENVIRONMENT` | 环境命名空间 |
| `LISOPS_HTTP_HOST`, `LISOPS_HTTP_PORT` | 监听地址和独立端口 |
| `LISOPS_AI_TARGET`, `LISOPS_AI_DEADLINE` | AI RPC目标URI和调用期限 |
| `LISOPS_DB_URL`, `LISOPS_DB_USERNAME`, `LISOPS_DB_PASSWORD` | PostgreSQL运行账户连接 |
| `LISOPS_DB_MIGRATION_USERNAME`, `LISOPS_DB_MIGRATION_PASSWORD` | 仅control-plane使用的迁移账户 |
| `LISOPS_DB_SCHEMA`, `LISOPS_DB_POOL_SIZE` | 业务schema和连接池上限 |
| `LISOPS_DB_CONNECTION_TIMEOUT`, `LISOPS_DB_MIGRATION_LOCK_TIMEOUT` | 连接和迁移锁等待上限 |

共同运行和日志配置位于 `lisops-common`；Nacos、Redis、RabbitMQ 及浏览器安全配置位于 `lisops-infrastructure`；AI、MinIO 和时序连接配置位于 control-plane。各角色的 `application.yaml` 显式导入所需配置资源；数据库迁移 SQL 位于 `lisops-infrastructure/src/main/resources/db/migration`。按角色选择的设施注入以下变量；实际配置文件应保存在 Git 忽略目录，通过部署工具加载到进程环境。

| 环境变量 | 用途 |
| --- | --- |
| `LISOPS_NACOS_HOST`, `LISOPS_NACOS_PORT`, `LISOPS_NACOS_USERNAME`, `LISOPS_NACOS_PASSWORD` | 带鉴权的服务注册与发现 |
| `LISOPS_REDIS_HOST`, `LISOPS_REDIS_PORT`, `LISOPS_REDIS_PASSWORD` | 具有项目及环境命名空间的缓存 |
| `LISOPS_MQ_HOST`, `LISOPS_MQ_PORT`, `LISOPS_MQ_USERNAME`, `LISOPS_MQ_PASSWORD`, `LISOPS_MQ_VHOST` | 基础合成事件通道 |
| `LISOPS_MQ_MANAGEMENT_ENDPOINT` | 可选的 RabbitMQ management origin，告警通道核验实际拓扑和禁用 alternate exchange |
| `LISOPS_S3_ENDPOINT`, `LISOPS_S3_ACCESS_KEY`, `LISOPS_S3_SECRET_KEY` | S3 对象存储 |
| `LISOPS_VM_ENDPOINT` | 时序指标写入和查询 |
| `LISOPS_DIAGNOSTIC_TOKEN` | 受限诊断和指标导出凭据 |

初始化数据库及迁移账户后，先启动 Python 服务，再启动 control-plane 完成迁移，最后分别启动两个 gateway 和 task-worker。每个 Java 进程使用独立的监听端口及实例 ID；通过各自的 `/readyz` 确认依赖可用。control-plane 和 API gateway 还必须配置登记的浏览器 Origin、服务间凭据及数据库备份之外的恢复信任目录；首次管理员使用一次性受限密码文件，详见 [身份与资产服务说明](lisops-control-plane/README.md)。生产浏览器入口与 gateway 到 control-plane 使用 HTTPS，按部署方式配置 `server.ssl.*`；生产 AI RPC 按 `application-ai-tls.yaml` 配置客户端证书、私钥和信任 CA。回环 HTTP 必须显式启用 `LISOPS_BROWSER_LOCAL_LOOPBACK_HTTP`，其他环境不允许该例外。

API gateway 与 agent gateway 不引入数据库客户端；control-plane 执行 Flyway 迁移；task-worker 使用运行账户。迁移账户应预先为运行账户设置业务 schema 的 USAGE、普通业务表的 SELECT/INSERT/UPDATE/DELETE 及序列的 USAGE/SELECT；不授予 CREATE 或表所有权。审计表只允许应用 SELECT/INSERT，迁移会撤销其 UPDATE/DELETE/TRUNCATE，并以数据库触发器保护。

实体主键及引用列使用 PostgreSQL `bigint` 保存正数雪花 ID，接口与 URL 使用规范十进制字符串。实体关系由服务事务校验并显式清理，数据库不建立物理外键；主键、唯一、非空和检查约束继续生效。运行发号采用 CosId 的 PostgreSQL 节点租约与时钟回退保护，官方 `cosid_machine` 租约表保留组件定义的字段类型。首次启用此版本请将 `LISOPS_DB_SCHEMA` 指向未写业务数据的新 schema；仅保留标准安装种子的旧版本空 schema 可以继续迁移。含业务数据或修改过安装角色的 schema 会明确拒绝迁移，已有记录不会自动删除。会话、样本、缓冲代际和请求关联的随机 UUID 保持各自用途。

公开基础入口为 `/api/v1/identity`、`/livez`、`/readyz` 与 `/openapi.json`；身份和资产合同从 `/openapi/identity-hosts.json` 导出。业务入口 `/api/v1/auth`、`/users`、`/roles`、`/hosts`、`/host-groups` 和 `/audit-events` 使用独立的浏览器身份与服务端授权。HTTP 返回统一包含 `code`、`message`、`data`、`requestId`、`traceId`。HTTP 与 AI gRPC 共用 OpenTelemetry SDK：合法 W3C `traceparent` 优先，SDK 创建服务端 span，官方 gRPC instrumentation 创建和结束客户端子 span；默认未配置外部 exporter。明文 AI 连接仅允许显式 `local` 或 `foundation-test` profile 下的 loopback 目标；其他环境使用 TLS。

拥有 `audit:read` 权限的用户可通过 `GET /api/v1/audit-events/export` 下载当前页审计 JSON。导出与查询共用 `traceId`、`action`、`outcome`、`actorId` 过滤条件及 `page`、`size` 分页；`page` 为 1–100000，`size` 为 1–100，默认分别为 1、20。响应 `data` 包含 `items`、`total`、`page`、`size`，明确标明当前页范围；如需其他页，应分别请求，连续请求不保证跨页快照一致。每条记录仅含 `id`、`occurredAt`、`actorId`、`action`、`target`、`outcome`、`traceId`、`requestId`，下载响应禁止缓存。

`foundation-test` profile只用于隔离验证，会额外装载合成RPC、基础实体与受控异常路由。它们不代表已实现诊断、任务或探针业务。
