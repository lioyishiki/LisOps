# lisops-common

四个 Java 运行角色共用的普通运行基础库，依赖 `lisops-shared-contracts`，没有独立启动入口，也不提供自定义 starter。

`io.lisops.foundation` 在本模块保存共同运行配置、HTTP 响应与异常、trace 传播、健康聚合、指标合同及无外部设施的路径和秘密处理边界。各角色通过 `@Import(PlatformConfiguration.class)` 显式导入共同配置，仅扫描自己的业务包。本库不注册 `AutoConfiguration.imports`，不引入 JDBC、Flyway、AMQP、Redis、Nacos、MinIO、Sa-Token 或 AI gRPC 传输客户端；所需官方 starter 由运行角色的 POM 直接声明。

本库提供 OpenTelemetry SDK 和官方 W3C 传播器；control-plane 的 AI gRPC 客户端与 HTTP 共用该 SDK。HTTP 创建真实服务端 span，合法 `traceparent` 优先；无效或全零头回退合法 `X-Trace-Id`，旧标识通过 SDK 的 `IdGenerator` 扩展点保留为根链路。gRPC 官方 instrumentation 创建子客户端 span，并在流结束、取消或到期时结束。请求标识继续独立传播；跨度属性只保存固定方法、路由模板及状态，不包含原始 URL 或 HTTP 异常正文。默认遵守上游采样标志，未采样请求仍传播有效身份。

SDK 由 Spring 统一关闭；默认未配置外部 exporter，不向链路采集端发送数据。需要导出时可登记 SDK `SpanProcessor`，由同一 SDK 管理处理器生命周期。

Nacos、Redis、AMQP、数据库和浏览器安全的项目适配放在 `lisops-infrastructure`。运行角色直接引入所需官方 starter 或 SDK，并显式导入相应普通配置类。AI、时序和 MinIO 适配属于 control-plane，不进入共同运行库。本库只要求共同诊断令牌，设施各自校验选用配置。健康聚合保留各角色关键依赖集合，缺失关键探测仍为 DOWN，诊断列表只显示实际装载的探测。

`lisops-shared-contracts` 可单独构建和使用，不会引入 Spring 或数据库客户端。Flyway SQL 资源归属 `lisops-infrastructure`，名称和迁移合同保持不变。

基础故障注入与验证路由仅在显式启用 `foundation-test` profile 时装载。发布运行时使用默认 profile、真实环境配置和 TLS 端点。
