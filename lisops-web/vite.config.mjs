// 开发构建入口：启用 Vue 编译，并仅在显式提供目标地址时代理业务 API。
import { defineConfig } from 'vite';
import vue from '@vitejs/plugin-vue';

const proxyTarget = process.env.LISOPS_API_PROXY_TARGET;

export default defineConfig({
    plugins: [vue()],
    server: proxyTarget
        ? { proxy: { '/api': { target: proxyTarget, changeOrigin: false } } }
        : undefined
});
