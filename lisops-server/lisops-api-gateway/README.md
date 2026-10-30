# 浏览器 API 网关

网关沿用 Servlet 安全链，校验路径、TLS、精确 Origin 和 JSON 写入边界；业务接口由 Spring Cloud Gateway MVC 功能路由与官方 `ClientHttpRequestFactoryProxyExchange` 转发。控制面实例由 Spring Cloud LoadBalancer 选择，服务名按运行环境隔离。

请求只传播 Cookie、Content-Type、Origin 和 X-CSRF-Token。服务间凭据、客户端地址及追踪头由网关注入；响应仅传播 Set-Cookie、Content-Type、Cache-Control、Content-Disposition 和 X-Content-Type-Options，保留上游状态及原始正文。原始路径和查询串直接用于目标 URI，避免查询参数解码后重建导致语义变化。

普通业务请求最多 64 KiB，查询串最多 4096 字符。普通响应最多 1 MiB，精确匹配 `/api/v1/hosts/{hostId}/metrics/query` 且主机 ID 为规范正 BIGINT 十进制字符串的指标查询最多 16 MiB。全部响应在写入浏览器前完成有界预读，失败统一返回 `ROUTE_UNAVAILABLE`，不输出部分成功正文或底层异常。

普通调用总期限为 5 秒，证据及 `diagnostic-query` 为 13 秒，均包含响应头之后的正文读取。Spring 官方 `OkHttp3ClientHttpRequestFactory` 和拦截链负责底层 HTTP 适配，项目拦截器只约束字节预算并完整预读；请求复制、响应写出和代理生命周期由官方 Gateway MVC 实现。禁用自动重试和重定向，连接期限为 1 秒。该 Spring 6 工厂已弃用、计划在 Spring 7 移除，升级前须重新选择并验证能保持总期限、禁重试和完整预读合同的官方传输实现。

生产浏览器入口及到控制面的连接使用 TLS。显式本地 HTTP 模式仅允许回环监听和回环发现目标。配置方式及外部凭据要求见[后端说明](../README.md)。

`foundation-test` profile 额外提供合成诊断转发 `/foundation/ai/diagnose`，总期限 3 秒，响应最多 256 KiB；其他 profile 不注册此路由。
