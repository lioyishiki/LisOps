# lisops-platform-starter

四个 Java 运行角色共用的运行基础模块，依赖 `lisops-shared-contracts`，没有独立启动入口。

`io.lisops.foundation` 按职责保存配置绑定、HTTP 响应与异常、身份安全、trace 传播、数据库迁移、服务注册、gRPC 和基础设施客户端。各角色仍由原入口按角色和 profile 装配；配置资源和 Flyway 脚本的名称及内容保持一致。

HTTP 与 AI gRPC 共用 OpenTelemetry SDK 和官方 W3C 传播器。HTTP 创建真实服务端 span，合法 `traceparent` 优先；无效或全零头回退合法 `X-Trace-Id`，旧标识通过 SDK 的 `IdGenerator` 扩展点保留为根链路。gRPC 官方 instrumentation 创建子客户端 span，并在流结束、取消或到期时结束。请求标识继续独立传播；跨度属性只保存固定方法、路由模板及状态，不包含原始 URL 或 HTTP 异常正文。默认遵守上游采样标志，未采样请求仍传播有效身份。

SDK 由 Spring 统一关闭；默认未配置外部 exporter，不向链路采集端发送数据。需要导出时可登记 SDK `SpanProcessor`，由同一 SDK 管理处理器生命周期。

当前模块集中管理现有运行依赖，尚未拆成按设施选择的多个 starter；引入本模块会携带其传递依赖。`lisops-shared-contracts` 可单独构建和使用，不会因此引入 Spring 或数据库客户端。

基础故障注入与验证路由仅在显式启用 `foundation-test` profile 时装载。发布运行时使用默认 profile、真实环境配置和 TLS 端点。
