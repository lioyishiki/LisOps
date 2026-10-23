# lisops-server

Java 21、Maven Wrapper 3.9.11后端工程。四个角色分别打包、运行和停止，当前提供运行基础；主机管理、用户登录、调度和真实探针接入尚未实现。

```shell
./mvnw clean verify
```

Windows使用 `mvnw.cmd`。集成验证使用 `./mvnw -Pintegration verify`，必须准备独立基础设施并注入所有测试环境变量，缺项会失败。

每个角色通过 `java -jar lisops-<role>/target/lisops-<role>-0.1.0-SNAPSHOT.jar` 启动。配置按运行、数据库、AI与日志职责拆分存放，共享设置由每个角色的 `application.yaml` 导入。仓库中只有环境变量引用；实际端点和秘密由运行环境注入。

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

依赖连接配置分别位于共享资源的 `foundation-nacos.properties`、`foundation-redis.properties`、`foundation-broker.properties`、`foundation-storage.properties`、`foundation-metrics.properties` 和 `foundation-management.properties`。必须另外注入以下变量；实际配置文件应保存在 Git 忽略目录，通过部署工具加载到进程环境。

| 环境变量 | 用途 |
| --- | --- |
| `LISOPS_NACOS_HOST`, `LISOPS_NACOS_PORT`, `LISOPS_NACOS_USERNAME`, `LISOPS_NACOS_PASSWORD` | 带鉴权的服务注册与发现 |
| `LISOPS_REDIS_HOST`, `LISOPS_REDIS_PORT`, `LISOPS_REDIS_PASSWORD` | 具有项目及环境命名空间的缓存 |
| `LISOPS_MQ_HOST`, `LISOPS_MQ_PORT`, `LISOPS_MQ_USERNAME`, `LISOPS_MQ_PASSWORD`, `LISOPS_MQ_VHOST` | 基础合成事件通道 |
| `LISOPS_S3_ENDPOINT`, `LISOPS_S3_ACCESS_KEY`, `LISOPS_S3_SECRET_KEY` | S3 对象存储 |
| `LISOPS_VM_ENDPOINT` | 时序指标写入和查询 |
| `LISOPS_DIAGNOSTIC_TOKEN` | 受限诊断和指标导出凭据 |

初始化数据库及迁移账户后，先启动 Python 服务，再启动 control-plane 完成迁移，最后分别启动两个 gateway 和 task-worker。每个 Java 进程使用独立的监听端口及实例 ID；通过各自的 `/readyz` 确认依赖可用。生产环境还需按 `application-ai-tls.yaml` 配置客户端证书、私钥和信任 CA；本地明文验证须明确选择 `local` profile。

API gateway与agent gateway不建立数据库连接；control-plane执行Flyway迁移；task-worker只使用运行账户。运行账户需要业务schema的USAGE、表的SELECT/INSERT/UPDATE/DELETE及序列的USAGE/SELECT，不授予CREATE或表所有权。迁移账户应预先为运行账户设置默认表/序列权限。

公开入口为 `/api/v1/identity`、`/livez`、`/readyz` 与 `/openapi.json`。HTTP返回统一包含 `code`、`message`、`data`、`requestId`、`traceId`。W3C `traceparent` 优先，服务生成新的span并向RPC传播。明文AI连接仅允许显式 `local` 或 `foundation-test` profile下的loopback目标；其他环境使用TLS。

`foundation-test` profile只用于隔离验证，会额外装载合成RPC、基础实体与受控异常路由。它们不代表已实现诊断、任务或探针业务。
