# lisops-web

Vue 3 与 TypeScript 管理界面。目前提供可构建的静态页面壳；主机监控、登录、任务调度与 AI 诊断尚未接入。

使用 Node.js 24.15.0、npm 11.12.1：

```sh
npm ci
npm run build
npm run dev
```

`npm run typecheck` 检查 TypeScript 源文件；Vue 单文件组件由 Vite 的 Vue 编译器处理。生成的 API 类型位于 `src/generated/`，由仓库根目录的 `python scripts/generate-openapi.py` 更新，不能手工修改。
