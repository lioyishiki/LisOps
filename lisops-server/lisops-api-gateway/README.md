# 浏览器 API 网关

网关直接使用 `spring-cloud-starter-gateway-server-webflux`。Spring Cloud Gateway 官方路由、`ReactiveLoadBalancerClientFilter`、`NettyRoutingFilter` 和 `NettyWriteResponseFilter` 完成实例选择和 HTTP 代理；Reactor Netty 的连接池及资源由框架管理，版本由 Spring Boot / Cloud BOM 管理。Nacos 提供服务发现，控制面服务名按运行环境隔离。

WebFlux 安全过滤链校验路径、TLS、精确 Origin 和 JSON 写入边界，并保护内部管理接口。网关不装载 Servlet 会话组件；会话、CSRF、动作权限和主机资源授权由控制面核验。业务服务之间的声明式 HTTP 调用继续使用 OpenFeign。

请求只传播 Cookie、Content-Type、Origin 和 X-CSRF-Token。服务间凭据、客户端地址及追踪头由网关注入；响应仅传播 Set-Cookie、Content-Type、Cache-Control、Content-Disposition 和 X-Content-Type-Options，保留上游状态及原始正文。原始路径和查询串直接用于目标 URI，避免查询参数解码后重建导致语义变化。

GET 和 HEAD 收到的正文经过预算检查后丢弃，官方客户端按零字节正文重建传输长度，可生成 `Content-Length: 0`。浏览器网关关闭未使用的 JSON 到 gRPC 转换过滤器；AI 的 gRPC 通信由控制面负责。

普通业务请求最多 64 KiB，查询串最多 4096 字符。普通响应最多 1 MiB，精确匹配 `/api/v1/hosts/{hostId}/metrics/query` 且主机 ID 为规范正 BIGINT 十进制字符串的指标查询最多 16 MiB。全部响应在写入浏览器前完成有界预读，失败统一返回 `ROUTE_UNAVAILABLE`，不输出部分成功正文或底层异常。

普通调用总期限为 5 秒，证据及 `diagnostic-query` 为 13 秒，均包含响应头之后的正文读取。项目过滤器通过 Spring `DataBufferUtils.join` 限制实际正文大小，并对完整上游处理施加 Reactor 总期限；完整预读成功后才写入浏览器。网络读间隔超时不充当完整调用的总期限。底层 HTTP 使用官方 Reactor Netty 客户端，禁用自动重试和重定向，连接期限为 1 秒。

生产浏览器入口及到控制面的连接使用 TLS。显式本地 HTTP 模式仅允许回环监听和回环发现目标。配置方式及外部凭据要求见[后端说明](../README.md)。

`foundation-test` profile 额外提供合成诊断转发 `/foundation/ai/diagnose`，总期限 3 秒，响应最多 256 KiB；其他 profile 不注册此路由。
