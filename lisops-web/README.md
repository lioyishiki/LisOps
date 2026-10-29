# lisops-web

Vue 3 与 TypeScript 管理界面，提供 Cookie 登录与会话恢复、主机资产、分组、用户角色与主机授权、审计、探针连接、指标图表、规则告警和只读诊断证据。主机建档不代表探针在线；远程任务和 AI 推理尚未提供。

`src/views/` 编排页面动作与状态，`src/components/` 承载表单和展示；两者通过 `src/api/` 中按业务划分的有类型方法访问服务，不拼装接口路径。`api/client.ts` 统一管理 Cookie、CSRF、超时、错误和响应结构验证，`api/metrics.ts` 复用目录及登记映射读取。`src/composables/` 保存会话、操作状态、轮询、响应代次与分页范围规则；`src/generated/` 仅接收协议生成结果。

指标页使用受控时间窗、聚合方式和已登记系列，最多同时显示五图。缺口断开，未确认点不进入曲线；悬停或数据表可查看时间、单位和质量。告警页维护阈值规则、人工确认与生命周期时间线，数值证据通过 VM 重新查询。证据页按类型请求进程、指定日志、指标和平台变更，展示来源、哈希、期限和缺失状态，可按证据 ID 重读私有快照。

使用 Node.js 24.15.0、npm 11.12.1：

```sh
npm ci
npm run build
npm test
npm run dev
```

页面从同源 `/api/v1` 请求真实服务，不提供模拟账户或资产。生产部署应由 Web 服务器将此目录的构建产物作为静态资源提供，并将 `/api/v1` 转发到 API gateway。开发时可通过进程环境变量 `LISOPS_API_PROXY_TARGET` 指定 gateway 的 origin 后启动 Vite；该地址由使用者在运行时提供，不写入仓库。代理保留浏览器 Origin，后端 `LISOPS_BROWSER_ORIGINS` 必须精确登记实际页面 origin（无路径或结尾斜杠）。

生产登录使用 HTTPS、Secure/HttpOnly Cookie。仅在显式回环 HTTP 开发环境中，后端可启用 `LISOPS_BROWSER_LOCAL_LOOPBACK_HTTP=true`，使用独立的本地 Cookie。前端不将会话、密码、CSRF 或注册秘密放入浏览器持久存储、URL 或日志；CSRF 仅保存在内存，刷新通过受保护的 session 接口恢复。注册秘密只在签发响应后显示一次，关闭或切换后台后清除，后续只能查询元数据。

按钮按动作权限显示，具体资源访问始终由服务端验证。401 返回登录页；403 提示权限问题；409 保留编辑输入并提示核对最新版本。请求设置 15 秒超时，失败会明确提示，不以空资产列表替代错误。

审计页面支持按当前筛选条件导出所选页的 JSON 文件，每页 20 条，包含总数和分页信息。导出仍由服务端校验 `audit:read`；下载前会校验响应字段，拒绝额外字段和错误响应。需要其他页时先切换页码再导出。

`npm run typecheck` 使用 `vue-tsc` 检查 TypeScript 和 Vue 单文件组件，`npm test` 检查 HTTP 认证传输与响应边界。`src/generated/` 下的类型与运行时响应结构均从协议生成，不应手动修改。在仓库根目录执行：

```sh
python scripts/generate-openapi.py
python scripts/generate-identity-hosts-openapi.py
python scripts/generate-identity-hosts-openapi.py --check
```
