# 本地基础设施

这里提供 LisOps 开发依赖的 Docker Compose 配置和 PowerShell 管理脚本。默认项目名为 `lisops-local`，包含 PostgreSQL、Redis、RabbitMQ、Nacos、VictoriaMetrics 和 MinIO 六项服务。业务服务、Web 页面和探针需分别开发和部署。

## 前置条件

- Docker Desktop 使用 Linux 容器，Docker Engine 与 Compose 插件可用。
- PowerShell 7、Python 3.12；构建 MinIO 还需要 Git、Go 1.27.3 和访问源码、模块与基础镜像源的网络。
- Docker 至少分配 4 个 CPU、14 GiB 内存，数据所在磁盘保留至少 64 GiB 可用空间；具体资源锁定见 [images.lock.json](images.lock.json)。
- 下表十个宿主端口可用。脚本遇端口占用会失败，并保留已有服务。

所有命令从仓库根目录运行。脚本支持 `-DockerContext <context>` 或 `-DockerHost <endpoint>` 选择 Docker 目标，两者不能同时使用；TCP Docker 目标仅允许本机回环地址。目标选择应在构建、启动、诊断、停止和清理时保持一致。

## 初始化和启动

```powershell
pwsh -File deploy/local/init-local.ps1
pwsh -File deploy/local/preflight-local.ps1
pwsh -File deploy/local/build-minio.ps1
pwsh -File deploy/local/start-local.ps1
```

初始化在 `deploy/local/.env` 生成独立随机开发凭证，重跑保留现有值。`.env` 不纳入 Git；缺少必需变量时只报告变量名。变量用途见 [.env.example](.env.example)，不要把示例文件当作可登录凭证。

MinIO 使用固定源码版本本地构建，首次运行不能跳过构建。构建版本与校验链见 [source.lock.json](minio/source.lock.json)，许可说明见 [NOTICE.md](minio/NOTICE.md)。启动脚本先初始化和预检，再检查本地 MinIO 镜像；缺失时以 `MINIO_IMAGE_MISSING` 退出并给出构建命令。它最多等待 300 秒，只有六个服务全部通过健康检查才返回 `READY`。

| 服务 | 本机地址 | 身份与存储 |
| --- | --- | --- |
| PostgreSQL 16 + pgvector 0.8.7 | `127.0.0.1:15432` | `.env` 的 `POSTGRES_*`；独立数据卷 |
| Redis 8.2 | `127.0.0.1:16379` | `REDIS_PASSWORD`；启用认证和 AOF |
| RabbitMQ 4 | AMQP `127.0.0.1:15673`；管理台 [15672](http://127.0.0.1:15672/) | `RABBITMQ_DEFAULT_*`；消息和拓扑持久卷 |
| Nacos 3.2.4 | 控制台 [18080](http://127.0.0.1:18080/)；API `127.0.0.1:18848`；gRPC `127.0.0.1:19848` | `NACOS_ADMIN_*`；独立内嵌存储卷 |
| VictoriaMetrics | [127.0.0.1:18428](http://127.0.0.1:18428/) | 独立指标数据卷；保留期由配置锁定 |
| MinIO | S3 `127.0.0.1:19000`；控制台 [19001](http://127.0.0.1:19001/) | `MINIO_ROOT_*`；UID/GID 10001 和独立对象数据卷 |

容器之间使用服务名及容器端口，例如 `postgres:5432`、`redis:6379`、`rabbitmq:5672` 和 `nacos:8848`；宿主端口用于本机客户端。Nacos 宿主 API 与 gRPC 端口相差 1000。

Nacos 使用新数据卷时，首次打开控制台需要按页面引导初始化默认 `nacos` 管理员，密码使用 `.env` 中的 `NACOS_ADMIN_PASSWORD`。`NACOS_ADMIN_*` 供客户端和验证工具读取，镜像本身不会自动应用这两个变量。下面的自动验证入口会完成首次初始化；已有数据卷继续使用原管理员密码。

## 诊断与故障处理

```powershell
pwsh -File deploy/local/diagnose-local.ps1
pwsh -File deploy/local/diagnose-local.ps1 -ReportFile .build/local-diagnosis.json
```

诊断只输出时间、项目、Docker/Compose 版本、锁定服务版本、运行镜像、服务状态、健康状态、端口检查和固定原因代码。锁定版本表示预期配置；实际运行镜像单独记录。Nacos 还检查 HTTP 状态接口及版本，VictoriaMetrics 检查 `/health` 返回 HTTP 200。退出码为 0 表示六项就绪，非 0 表示有依赖不可用或检查失败。诊断不收集完整配置、容器环境、完整 inspect 或服务日志。

| 原因代码 | 处理方式 |
| --- | --- |
| `DOCKER_UNAVAILABLE` / `COMPOSE_UNAVAILABLE` | 启动 Docker Desktop，确认 Linux Engine 和 Compose 可用，再运行预检。 |
| `INITIALIZATION_FAILED` / `PREFLIGHT_FAILED` | 单独运行初始化和预检，按脱敏输出补全变量、工具或资源。 |
| `MINIO_IMAGE_MISSING` | 在同一个 Docker 目标运行源码构建脚本，再启动。 |
| `MISSING_CONTAINER` / `NOT_RUNNING` | 检查所选项目和 Docker 目标；运行启动脚本。 |
| `HEALTH_STARTING` / `UNHEALTHY` | 检查资源与对应服务配置；等待后重跑诊断，持续失败则修复后重启该项目。 |
| `PORT_UNREACHABLE` / `LOOPBACK_BINDING_MISMATCH` | 核对十个端口的占用、Docker 转发和回环绑定，保留占用端口的其他项目。 |
| `NACOS_HTTP_NOT_READY` | Nacos 尚未通过业务 HTTP 就绪检查；核对资源、首次管理员初始化与版本。 |
| `VICTORIAMETRICS_HTTP_NOT_READY` | 指标库 HTTP 健康检查未成功；核对容器状态、资源和转发端口后重试。 |
| `ISOLATED_PROJECT_REQUIRED` / `VOLUME_OWNERSHIP_MISMATCH` | 清理目标不符合隔离边界或卷标签不匹配；停止清理，核对项目和数据归属。 |

## 停止和恢复

```powershell
# 停止容器，保留全部数据卷。
pwsh -File deploy/local/stop-local.ps1
pwsh -File deploy/local/start-local.ps1

# 移除容器和项目网络，仍保留数据卷；再次启动会重建容器并挂回原卷。
pwsh -File deploy/local/stop-local.ps1 -RemoveContainers
pwsh -File deploy/local/start-local.ps1
```

恢复时使用相同项目名、`.env` 和 Docker 目标。更换凭证不会自动修改已初始化数据卷内的账户。

## 自动验证

先在仓库自己的虚拟环境安装带精确版本和哈希的检查依赖：

```powershell
python -m venv .venv
.venv/Scripts/python -m pip install --require-hashes -r scripts/verify/requirements-infrastructure.txt
pwsh -File scripts/verify-infrastructure.ps1 -ReportDirectory .build/infrastructure-report
```

验证入口只使用仓库 `.venv` 的 Python 3.12；缺少环境或版本不匹配时给出上述安装步骤，不自动修改全局环境。报告目录必须不存在或为空。`-GoProxy https://goproxy.cn` 可指定源码构建使用的 HTTPS Go 模块代理；代理参数不能包含账户、密码或查询参数。

默认 `-Mode full` 从新的随机项目、独立凭证文件、空构建目录和不存在的 MinIO 镜像标签开始，实际构建镜像并检查六服务协议、认证拒绝、镜像和版本、容器内 DNS/端口、三种持久恢复以及逐项依赖故障恢复。`-Mode fresh` 执行冷构建、六服务协议和重启恢复，可用于独立复现。每次构建最多 30 分钟，服务启动最多 300 秒，单项依赖恢复最多 120 秒。

成功后只清理本次演练项目的容器、网络和卷，保留构建镜像及脱敏报告。失败时保留本次隔离资源和诊断，后续项目不会被清理；`-KeepOnFailure` 显式记录该保留意图。报告入口为指定目录下的 `gate-result.json`，只有所有必需步骤通过才返回退出码 0；失败和未执行步骤均使结果失败。VictoriaMetrics 合成样本始终有独立 run 标签，成功清理时随隔离数据卷删除。

## 隔离演练与删除边界

演练项目必须使用 `lisops-verify-<runId>`，其中 runId 为 6–32 位小写字母和数字；默认开发项目与其他项目不能交给清理脚本。可为演练单独创建环境文件：

```powershell
$project = 'lisops-verify-20261023a1'
$environment = 'deploy/local/.env.verify-20261023a1'
pwsh -File deploy/local/init-local.ps1 -EnvFile $environment
pwsh -File deploy/local/start-local.ps1 -ProjectName $project -EnvFile $environment
pwsh -File deploy/local/diagnose-local.ps1 -ProjectName $project -EnvFile $environment
pwsh -File deploy/local/stop-local.ps1 -ProjectName $project -EnvFile $environment

# 先只检查归属；确认需要删除该演练数据后执行实际清理。
pwsh -File deploy/local/reset-local.ps1 -ProjectName $project -EnvFile $environment -WhatIf
pwsh -File deploy/local/reset-local.ps1 -ProjectName $project -EnvFile $environment
```

固定宿主端口意味着同一个 Docker Engine 上的两套环境不能同时启动。独立的全新恢复演练应选择空 Docker 目标，并确认无该项目的数据卷、MinIO 目标镜像或构建缓存，再依据初始化、源码构建和启动流程操作；普通停止和重启不能证明全新恢复。

`reset-local.ps1` 删除前逐个检查容器的 Compose 项目/服务标签，以及挂载卷和同名前缀卷的项目/卷名标签。只要名称或标签不匹配就拒绝清理。通过后仅对该演练项目执行 `down --volumes --remove-orphans`，不执行 Docker 全局 prune，不删除默认开发项目和其他项目的数据。
