# lisops-task-worker

任务处理角色，提供独立进程及运行账户连接池。尚未实现调度或远程命令业务。

使用上级工程的 Maven Wrapper 构建，运行 `target/lisops-task-worker-0.1.0-SNAPSHOT.jar`。启动前通过环境变量注入运行设置，配置项见 [后端说明](../README.md)。
