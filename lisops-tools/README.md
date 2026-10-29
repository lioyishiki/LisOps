# lisops-tools

独立的工程工具模块，不进入探针和服务运行依赖。Go `tool` 指令与 `go.sum` 锁定 Gitleaks 8.30.1 及其依赖；工具编译、模块下载和完整性检查使用 Go 官方工具链。

```shell
go -C lisops-tools tool gitleaks version
python scripts/check-secrets.py --report .build/public-secrets.json --negative-self-test
```

秘密扫描针对 Git 暂存版本，也支持 `--file` 和 `--directory`。Gitleaks 承担通用识别，`.gitleaks.toml` 只补充项目原有的明确凭据赋值规则。包装器输出路径和规则名，不输出命中原文；临时文本和脱敏报告在退出时清理。本机路径、私网端点与配置占位策略由 `check-public-config.py` 检查。
