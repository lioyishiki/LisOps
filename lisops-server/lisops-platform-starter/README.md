# lisops-platform-starter

四个 Java 运行角色共用的运行基础模块，依赖 `lisops-shared-contracts`，没有独立启动入口。

`io.lisops.foundation` 按职责保存配置绑定、HTTP 响应与异常、身份安全、trace 传播、数据库迁移、服务注册、gRPC 和基础设施客户端。各角色仍由原入口按角色和 profile 装配；配置资源和 Flyway 脚本的名称及内容保持一致。

当前模块集中管理现有运行依赖，尚未拆成按设施选择的多个 starter；引入本模块会携带其传递依赖。`lisops-shared-contracts` 可单独构建和使用，不会因此引入 Spring 或数据库客户端。

基础故障注入与验证路由仅在显式启用 `foundation-test` profile 时装载。发布运行时使用默认 profile、真实环境配置和 TLS 端点。
