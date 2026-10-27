# 真实只读诊断来源捕获

状态：`PLANNED`。此目录提供真实平台的可执行入口；代码自检不等于端到端已运行，也不判定整体功能。

脚本通过开启 TLS 主机名和可信根验证的 Java API，依次获取 Linux 进程、管理员指定自定义日志、已确认 VM 指标、已有真实平台操作变更，再从证据引用重读。它不启动任务执行功能、不调用终端、不直接读取数据库或对象存储，也不制造平台变更记录。

运行前由操作者准备真实 Linux Agent、已登记指标、批准日志、真实规则等业务操作和已有登录会话。将配置保存在仓库外，或已被忽略的 `.local/diagnostic-evidence.json`，不要上传会话、内网地址或本机路径。配置字段如下，所有示例值都必须由真实环境替换：

```json
{
  "baseUrl": "https://platform.example.invalid",
  "origin": "https://platform.example.invalid",
  "caFile": "/external/trusted-ca.pem",
  "cookie": "REPLACE_WITH_EXISTING_SESSION_COOKIE",
  "csrfToken": "REPLACE_WITH_EXISTING_SESSION_CSRF",
  "hostId": "REPLACE_WITH_REAL_HOST_UUID",
  "agentId": "REPLACE_WITH_REAL_LINUX_AGENT_UUID",
  "logSourceId": "approved_custom",
  "metricSeries": {"metric": "lisops_host_cpu_utilization_percent_v1", "dimensions": {}},
  "expected": {
    "process": {"name": "approved-test-process", "pid": 123, "minCpuPercent": 0.01},
    "log": {"marker": "PUBLIC_TEST_EVENT_MARKER", "forbiddenSecrets": ["fake-test-secret-sentinel"]},
    "vm": {"min": 0, "max": 100},
    "actualChanges": {
      "changeId": "REAL_EXISTING_CHANGE_UUID",
      "actorId": "REAL_ACTOR_UUID",
      "action": "REAL_ACTION",
      "outcome": "REAL_OUTCOME",
      "correlationId": "REAL_CORRELATION"
    }
  }
}
```

自定义日志事件、真实操作变更和指标应在运行前五分钟内产生。进程需持续存在并出现在前一百项中。`expected` 必须在请求前独立填写，禁止从捕获结果反向填写。测试秘密仅使用人工假哨兵，不放真实口令。证据输出也应写入 `.build` 等忽略目录。

```text
python tests/e2e/diagnostic_evidence_real/run.py --config .local/diagnostic-evidence.json --output .build/diagnostic-evidence-real
python tests/e2e/diagnostic_evidence_real/run.py --config .local/diagnostic-evidence.json --verify .build/diagnostic-evidence-real/manifest.json
```

每个对象保存 Java API 实际返回 `data` 的 UTF-8 字节，并独立复算归档 SHA256 和对象大小；若 API 再编码改变原始字节，则明确失败，需要平台提供保持原对象字节的受权读取边界，不能改用 Python 重序列化凑哈希。manifest 记录来源、主机、Agent、连接代次、采样/接收时间、七天 TTL、引用及当前认证用户。归档时的权限策略仍以平台受权数据库台账为准，脚本不自行证明不可见的数据库字段。

四类来源缺失、内容为空/不满足预期、秘密未脱敏、错主机/来源、过期、hash 不符或删除任一 fixture 都返回非零。捕获成功只表明本次四来源引用和预期已核验；配额、撤权、存储故障、七天清理等反例由独立测试流程另行执行。
