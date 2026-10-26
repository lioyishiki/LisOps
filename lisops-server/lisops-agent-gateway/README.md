# lisops-agent-gateway

探针接入服务，通过 HTTPS 注册和 WSS 长连接接入 Linux amd64、Windows amd64 探针。支持独立身份校验、心跳确认、连接替换、吊销检查，以及无副作用的基础信息探测。

`POST /agent/v1/register` 交换一次性主机注册凭证；`GET /agent/v1/connect` 升级 WSS，身份通过 `Authorization: Bearer ...` 和 `X-Lisops-Agent-Id` 请求头传递。边缘端点必须使用 TLS，不接受 URL 中的身份。协议与消息样例见 [Agent 协议](../../contracts/agent/README.md)。

Control Plane 分配持久连接 epoch 并保存身份与状态，Gateway 只维护内存连接和 Redis 短期路由。每次有效心跳才刷新在线时间；TCP 连通和 WebSocket pong 不代表在线。路由丢失或身份校验依赖不可用时关闭连接，由探针重新鉴权连接。多实例探测按路由定向到连接所属实例。

内部接口使用独立的 `LISOPS_AGENT_SERVICE_TOKEN`，仅供服务间调用。`LISOPS_AGENT_INTERNAL_HTTP_LOOPBACK` 只允许显式配置的本机回环内部通信；机器注册和 WSS 始终需要 TLS。凭据、证书和依赖地址通过独立环境配置提供，不能写入公开配置。

使用上级工程的 Maven Wrapper 构建，运行 `target/lisops-agent-gateway-0.1.0-SNAPSHOT.jar`。启动前通过环境变量注入运行设置，配置项见 [后端说明](../README.md)。
