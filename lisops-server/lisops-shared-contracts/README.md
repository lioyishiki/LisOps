# lisops-shared-contracts

四个Java运行角色共用的配置、HTTP响应、trace传播、持久化与基础客户端代码。该模块没有独立启动入口。

基础故障注入和验证路由仅在显式启用 `foundation-test` profile 时装载，发布运行时应使用默认profile及TLS端点。
