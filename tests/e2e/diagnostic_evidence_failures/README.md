# 真实 API 拒绝矩阵

状态：`PLANNED`。本目录提供可执行入口，尚未对真实平台运行。共享相邻 `diagnostic_evidence_real` 捕获器的外部配置、TLS 和精确对象字节校验，不调用主机命令，不改变连接、文件权限或存储服务。

在原外部配置中补充 `rejections`，使用当前登录用户确实无权访问的另一真实主机，以及当前用户有权读取的已有有效证据。字段不得由脚本捕获结果反向伪造：

```json
{
  "rejections": {
    "forbiddenHostId": "REAL_HOST_OUTSIDE_CURRENT_PERMISSION_SCOPE",
    "integrityEvidenceId": "REAL_EXISTING_EVIDENCE_UUID",
    "integritySource": "process"
  }
}
```

```text
python tests/e2e/diagnostic_evidence_failures/run.py --config .local/diagnostic-evidence.json --output .build/diagnostic-rejections.json
```

运行时先确认真实会话和当前 CSRF，再向 Java API 发送跨主机、额外 `command` 字段、超过十五分钟日志窗口、进程 limit=101、采样窗口=249ms、日志 limit=201、未知证据 UUID 七项请求。请求中的命令字段只含拒绝哨兵字符串；每项必须返回独立预定的 400/403/404 及失败信封，网络错误和 5xx 不计入拒绝结果。第八项通过真实 Java API 读取有效引用、验证原哈希，再在内存中改成错误摘要并要求本地完整性校验失败，不篡改平台或 MinIO。

epoch 更替、deadline 到期、符号/硬链接、权限撤销、存储故障和对象过期仍为独立 `PLANNED` 场景，需要操作者提供明确隔离环境及注入配置后执行；脚本不会自动改本机或其他服务。报告只记录本次八项观察，不能替代这些尚未运行的场景。
