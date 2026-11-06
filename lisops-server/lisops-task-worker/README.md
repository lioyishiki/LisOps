# lisops-task-worker

任务工人消费当前环境的 `lisops.<environment>.tasks` 持久直连队列，以 Spring AMQP 官方容器执行手动确认。消息必须包含稳定的 `eventId`、`taskId` 和 `recoveryGeneration`；只有 PostgreSQL 收件箱提交后才确认消费。毒消息或持久接收失败经官方有限重试后进入 `.dead` 队列，死信不自动回流。

持久收件箱使用 PostgreSQL 三十秒租约和递增栅栏协调多个工人，每轮最多两项。派发前通过官方 OpenFeign 向控制面重新领取执行许可；控制面负责当前恢复代际、授权、审批和全局/主机并发裁决。网关通过共享路由写入精确探针连接。网络写入成功继续等待真实执行证据，不会将任务直接标为成功。RUNNING 任务仍轮询，以便投递后续取消。

离线与容量不足延后等待，不消耗传输失败预算。连续传输失败执行有限指数退避，十二次后保留 `REVIEW` 记录供人工处置。审批失效或探针身份改变同样停止自动投递。自动处理不会删除原意图、换代或创建新的执行尝试。

沿用 Java 服务的数据库、Nacos、RabbitMQ 环境变量，另需与控制面和探针网关一致的 `LISOPS_AGENT_SERVICE_TOKEN`。部署前先启动 control-plane 完成正式 Flyway 迁移，再启动本服务。生产内部 HTTP 使用 TLS；显式回环开发例外使用共享 `LISOPS_AGENT_INTERNAL_HTTP_LOOPBACK` 配置。配置只接受部署环境注入，不在仓库中保存实际地址或认证信息。
