# contracts/openapi

`foundation-v1.openapi.json` 描述服务骨架当前提供的 `/livez`、`/readyz` 和 `/api/v1/identity`，以及统一错误模型。运行中的 `/openapi.json` 导出同一份定义。

在仓库根目录运行：

```sh
python scripts/contracts_openapi.py
python scripts/generate-openapi.py
python scripts/generate-openapi.py --check
python scripts/generate-identity-hosts-openapi.py
python scripts/generate-identity-hosts-openapi.py --check
```

校验器覆盖本仓库采用的 OpenAPI 3.1 JSON schema 子集、唯一 operationId、共享错误模型及实际响应结构。`--responses captures.json` 接受 `{path,status,body}` 数组，对采集的真实响应进行结构校验。

`identity-hosts-v1.openapi.json` 描述已实现的登录、用户角色、主机资产、分组、资源授权、审计和一次性注册凭证 API；运行中的 `/openapi/identity-hosts.json` 导出同一份定义。对应生成器同时生成前端 TypeScript 类型和响应校验结构，版本固定在生成器中。人员会话只使用 Cookie；写入需登记 Origin 和会话绑定 CSRF，登录使用独立的一次性预登录 nonce。

实体 ID 统一引用 `EntityId`：规范正十进制字符串，最大值为 `9223372036854775807`。URL 参数、查询条件和 JSON 字段都保留字符串；UUID、数值、前导零、符号、空白和科学计数均不合法。浏览器复用生成的请求和响应 Schema，由 Ajv 校验，避免超过 JavaScript 安全整数范围时丢失精度。计数、版本和时间戳仍遵循各自的数值合同；随机关联号不属于实体 ID。

`platform-v1.examples.json` 保留为设计示例，任务、指标、诊断等未交付业务以该示例表示规划，实际已实现的身份与资产接口以 `identity-hosts-v1.openapi.json` 为准。基础生成工具版本锁定位于 `scripts/contracts-toolchain.lock.json`。
