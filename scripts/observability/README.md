# 隔离可观测性开发工具

这些工具使用 Python 3.11 以上版本及标准库。历史文件生成不连接平台；装载、生命周期检查和告警回放需要另行准备独占隔离环境。令牌、会话、数据库认证和实际地址只放在版本控制排除的外部配置，不能提交。

`capacity-series.json` 明确列出每探针二十条固定容量系列。两个网络速率指标属于合法采集目录，但不加入这份二十系列画像。磁盘 `mount=root`、网络 `device=aggregate` 必须由管理员先显式登记真实映射，工具不会自动扩大采集范围。

## 历史流

```text
python scripts/observability/metric_fixture.py --agents 11 --rounds 40320 --anchor <带时区UTC时刻> --identities <外部身份文件> --output .build/observability/history
```

身份文件结构为 `{"identities":[{"hostId":"240000000000000001","agentId":"240000000000000002"}]}`，身份数量必须与 `--agents` 一致。主机和探针必须是平台签发的雪花 ID，以正 int64 规范十进制字符串保存。未给身份文件时生成确定性的离线十进制占位身份，生成文件可供检查，但装载器会拒绝这些未经登记的身份。新流版本为 `lisops-host-history-v2`；sampleId 继续为 UUID。

七天半开窗口为 `11×20×40320=8,870,400` 个逻辑点，另有十分钟保护余量 `8,800` 个和三条清理恰界观测。支持用较小 `--agents`、`--rounds` 做开发检查；小文件不能证明完整规模。100 个探针需要独立执行与测量，不能从十一探针线性推断。

输出包括压缩 NDJSON 和 manifest，记录固定版本、种子、身份、窗口、合成接收字段、分母、流文件 SHA-256、实际生成耗时及速率。`firstReceivedAt/firstConfirmedAt` 明确是合成历史时间，不能宣称平台已经真实运行七天。文件中的数值仅写入 VM，PG 装载列只含身份、摘要、时间、质量和状态。

```text
python scripts/observability/load_metric_fixture.py --fixture .build/observability/history --config .build/observability/fixture.private.json
```

装载器要求两容器均带 `io.lisops.fixture=observability` 标签，VM 回环端口必须与该容器实际发布端口一致。PG schema 必须为 `lisops_observability_fixture_` 加三十二位小写十六进制，先应用正式迁移并准备真实绑定身份与 root/aggregate 映射，指标点账必须为空。工具不创建账户、注册凭据或任意生产回填入口。PG 通过专用容器内部 socket 调用 psql，要求该隔离部署明确允许本地连接；不会把密码写到命令行。

每批最多一千点、二十系列，先导入 VM，再按原始标签/毫秒读回所有值并核对，最后提交无值 PG 元数据。异值、不可见、错误归属、配额或 SQL 失败都会非零退出。VM 和 PG 没有跨库原子性，失败可能留下 VM 原点；工具保留现场，不会自动清空环境或跳过失败继续声称完整装载。重试前应由环境维护者检查并重建这个专用 fixture 库。

## 接收生命周期短测

```text
python scripts/observability/check_metric_ledger.py --config .build/observability/fixture.private.json --maven <Maven可执行文件> --settings <外部镜像settings.xml> --local-repository <隔离缓存目录> --output .build/observability/ledger.log
```

入口运行真实 PG/VM 的 `MetricLedgerIntegrationTest`，在随机 schema 内应用正式迁移，覆盖精确原点确认、换 sampleId 去重、异值、十分钟后只读确认、数据库十五分钟期限、身份轮换、墓碑清理、不可用原因、摘要及登记。测试只模拟外部签名清单和 Redis 路由权威，数值存取和接收账使用真实组件。隔离边界时间 fixture 不等于实际等待十二/十六分钟的服务故障演练。

## 真实时钟告警回放

```text
python scripts/observability/replay_alerts.py --config .build/observability/fixture.private.json --case all --output .build/observability/replay
```

场景可选 `normal`、`threshold_boundary`、`short_spike`、`gap`、`restart`、`duplicate`。工具每十五秒真正采样，通过机器指标接收入口完成 PG→VM→原点核验→PG 确认，再通过已登录会话创建规则、查询图表、读取真实事件及证据，逐项断言数值、逻辑点数、事件 ID、持续时间、数量和恢复状态。阈值严格大于八十，恢复严格小于七十；三分钟触发和两分钟恢复均使用真实时钟，不缩短生产阈值。短尖峰不足三分钟必须没有阈值告警。

重启场景只重启已带专属标签的控制面容器，保留 PG/VM；三十秒内未恢复读 API 会明确失败。所有场景都需要专用且没有其他指标生产者干扰的当前身份。回放结束会通过正常版本校验禁用自己创建的规则，保留实际告警/事件/变更记录用于审查。真实场景需要数分钟到数十分钟，不应在日常单元检查中隐式执行。

外部配置至少包含以下结构，值由隔离环境维护者填写：

```json
{
  "isolatedFixture": true,
  "exclusiveFixtureIdentity": true,
  "postgres": {
    "container": "专属PG容器名",
    "database": "专属库名",
    "schema": "lisops_observability_fixture_加32位小写十六进制",
    "jdbcUrl": "jdbc:postgresql://回环IP:实际发布端口/专属库名",
    "user": "隔离用户",
    "password": "从环境取得的私有测试密码"
  },
  "victoriametrics": {"container": "专属VM容器名", "endpoint": "http://回环IP:实际发布端口"},
  "recoveryGeneration": "当前签名恢复代际",
  "controlContainer": "专属控制面容器名",
  "controlContainerPort": 8080,
  "controlEndpoint": "http://回环IP:实际发布端口",
  "browserContainer": "专属API网关容器名",
  "browserContainerPort": 8080,
  "browserEndpoint": "https://回环IP:实际发布端口",
  "browserHeaders": {"Cookie": "外部会话Cookie", "Origin": "批准来源", "X-CSRF-Token": "外部CSRF令牌"},
  "agentServiceToken": "外部机器服务令牌",
  "identity": {
    "hostId": "当前主机雪花ID字符串", "agentId": "当前探针雪花ID字符串", "connectionEpoch": 1,
    "gatewayId": "当前网关实例", "connectionId": "当前连接", "credentialVersion": 1,
    "recoveryGeneration": "当前签名恢复代际"
  }
}
```

缺配置时，联网入口输出 `PLANNED` 并以退出码二结束；真实失败以退出码一结束。生成/装载完成、生命周期短测和单个回放完成分别报告，不产生长期容量通过结论。连续至少六十分钟正常上传、同库故障及补传、十二/十六分钟 VM 故障、MQ 交错回调、真实 OS 来源和持续写入下滚动清理资源测量仍需在完整隔离环境独立运行；不能把未运行、模拟或文件生成计为通过。
