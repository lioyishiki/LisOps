# scripts

项目辅助脚本目录，用于存放构建、启动和日常维护所需的工具。

`verify-foundation.ps1` 每次创建独立 Python 3.12.10 虚拟环境，以 `--require-hashes` 安装基础设施验证依赖。完整检查使用独立 Maven repository、Wrapper 缓存、npm 缓存和 Go 缓存。默认通过 Maven Central 下载；也可用 `-MavenSettingsFile` 显式选择私有 settings 中的镜像，或唯一的活动 profile 仓库。原 settings 只读，认证由 Maven 从原文件读取，不复制凭据；每轮本地仓库仍从空目录开始。配置文件及本地镜像地址不应提交到仓库。失败日志和临时环境保留在被忽略的 `.build/` 下，便于本地诊断；CI 只归档脱敏 JSON。

`-Profile full` 为默认完整集成门禁；`-Profile build` 执行构建、单元、协议和源码负例检查，仅生成 `BUILD_ONLY` 报告。构建检查通过不表示完整集成通过。

正例需要 JDK 21；额外通过进程环境变量 `LISOPS_JDK8_HOME`、`LISOPS_JDK17_HOME` 提供拒绝测试所需 JDK。Java、Python 和基础依赖的服务配置按用途分别管理，入口不修改系统环境变量。

默认验证器创建隔离 Compose 项目、随机凭据及独立 MinIO 构建产物。MinIO 冷构建可通过 `LISOPS_BUILD_GO_PROXY` 指定不含凭据的 HTTPS 模块代理，校验数据库保持启用。已有依赖环境只能通过显式提供的私有配置文件使用；该文件与实际凭据不进入仓库。
