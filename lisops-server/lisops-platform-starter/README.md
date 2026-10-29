# lisops-platform-starter

四个 Java 运行角色共用的运行基础模块，依赖 `lisops-shared-contracts`，没有独立启动入口。

`io.lisops.foundation` 在本模块保存共同运行配置、HTTP 响应与异常、trace 传播、健康聚合、指标合同及无外部设施的路径和秘密处理边界。Boot 自动配置显式导入这些组件，各角色仅扫描自己的业务包。核心不引入 JDBC、Flyway、AMQP、Redis、Nacos、MinIO、Sa-Token 或 AI gRPC 传输客户端。

核心提供 OpenTelemetry SDK 和官方 W3C 传播器；选择 `lisops-starter-ai-grpc` 时，HTTP 与 AI gRPC 共用该 SDK。HTTP 创建真实服务端 span，合法 `traceparent` 优先；无效或全零头回退合法 `X-Trace-Id`，旧标识通过 SDK 的 `IdGenerator` 扩展点保留为根链路。gRPC 官方 instrumentation 创建子客户端 span，并在流结束、取消或到期时结束。请求标识继续独立传播；跨度属性只保存固定方法、路由模板及状态，不包含原始 URL 或 HTTP 异常正文。默认遵守上游采样标志，未采样请求仍传播有效身份。

SDK 由 Spring 统一关闭；默认未配置外部 exporter，不向链路采集端发送数据。需要导出时可登记 SDK `SpanProcessor`，由同一 SDK 管理处理器生命周期。

外部设施由 `lisops-starter-discovery-remote`、`redis`、`amqp`、`persistence`、`ai-grpc`、`object-storage`、`timeseries` 和 `browser-security` 分别装配；后七项使用相同的 `lisops-starter-` 前缀。浏览器身份设施依赖 Redis，其余设施依赖核心。运行角色按需要显式选择，配置资源跟随设施分发。核心只要求共同诊断令牌，设施各自校验选用配置。健康聚合保留各角色关键依赖集合，缺失关键探测仍为 DOWN，诊断列表只显示实际装载的探测。

`lisops-shared-contracts` 可单独构建和使用，不会引入 Spring 或数据库客户端。Flyway SQL 资源归属 `lisops-starter-persistence`，名称和迁移合同保持不变。

基础故障注入与验证路由仅在显式启用 `foundation-test` profile 时装载。发布运行时使用默认 profile、真实环境配置和 TLS 端点。
