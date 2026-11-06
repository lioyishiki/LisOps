# Foundation verification

`foundation.yml` 在 push、pull request 和手动触发时，使用标准 `ubuntu-24.04` runner 调用[公开验证入口](../../scripts/verify-foundation.ps1)的 `-Profile build`。该 profile 执行构建、单元、协议与静态检查，并单独报告结果；不启动基础依赖或应用服务。Java、Python、Node、npm 和 Go 的版本固定，Java 8/17 用于构建拒绝场景。验证器为本轮创建独立 Python 环境及构建缓存。

私有仓库的[标准 GitHub 托管 Linux runner](https://docs.github.com/en/actions/reference/runners/github-hosted-runners#standard-github-hosted-runners-for--private-repositories)提供 2 CPU、8 GB RAM 和 14 GB SSD。该工作流只承担 build profile。build 通过不表示完整集成验收通过。

`foundation-integration.yml` 只通过 `workflow_dispatch` 手动触发，要求显式填写 `runner` 标签，没有标准 runner 默认值或回退。它调用 `-Profile full`，构建并验证真实隔离依赖、应用及故障场景。完整验证要求 Linux amd64、Docker Engine >=27.0.0、Compose >=2.30.0；[资源锁文件](../../deploy/local/images.lock.json)要求至少 4 CPU、14 GiB Docker 可见内存和 64 GiB 空闲磁盘。运行前应准备满足要求且允许本仓库使用的 runner。工作流使用固定并发组，串行执行 full 以避免固定端口冲突；两个工作流的作业时限均为 90 分钟。

公开入口的 `-Profile` 默认为 `full`。完整工作流使用默认 managed 隔离环境，依赖凭据由验证器本轮生成。缺少工具、资源或任何必需断言失败，都会使对应作业失败。

报告按运行 ID 和重试次数写入独立目录，归档入口生成的脱敏 JSON 与命令日志，保留七天。子命令失败时，可按步骤编号和名称查阅对应的 `.log` 文件。工作流定义完成、build 成功或 full 尚未执行，均不能证明完整集成验收已通过；只有对应提交实际执行的 full 报告且所有必需检查通过，才能支持该结论。
