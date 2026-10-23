# contracts/openapi

`foundation-v1.openapi.json` 描述服务骨架当前提供的 `/livez`、`/readyz` 和 `/api/v1/identity`，以及统一错误模型。运行中的 `/openapi.json` 导出同一份定义。

在仓库根目录运行：

```sh
python scripts/contracts_openapi.py
python scripts/generate-openapi.py
python scripts/generate-openapi.py --check
```

校验器覆盖本仓库采用的 OpenAPI 3.1 JSON schema 子集、唯一 operationId、共享错误模型及实际响应结构。`--responses captures.json` 接受 `{path,status,body}` 数组，对采集的真实响应进行结构校验。

`platform-v1.examples.json` 保留为设计示例，里面的登录、主机、权限、任务等业务接口尚未实现，不能作为当前可调用接口。生成工具版本锁定位于 `scripts/contracts-toolchain.lock.json`。
