# lisops-api-gateway

API 入口角色，提供实例身份、统一 HTTP 契约、健康检查，并将 `/api/v1/auth`、用户角色、主机分组、资源授权、审计和注册凭证请求转发到控制服务。浏览器请求需通过精确 Origin 与 CSRF 检查；控制服务继续核对用户会话及动作和资源权限。

使用上级工程的 Maven Wrapper 构建，运行 `target/lisops-api-gateway-0.1.0-SNAPSHOT.jar`。启动前通过环境变量注入运行设置，配置项见 [后端说明](../README.md)。

浏览器安全与恢复信任配置与控制服务保持一致，分别由 `application-browser.properties`、`application-recovery.properties` 承载；不读取管理员初始化密码。网关通过 Nacos 发现控制服务，并使用 `LISOPS_BROWSER_SERVICE_TOKEN` 验证转发来源。生产转发使用 HTTPS；仅显式启用回环 HTTP 开发模式时使用 HTTP。
