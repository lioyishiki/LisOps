import { defineConfig } from 'vite';
import vue from '@vitejs/plugin-vue';

const proxyTarget = process.env.LISOPS_API_PROXY_TARGET;

export default defineConfig({
    plugins: [vue()],
    server: proxyTarget
        ? { proxy: { '/api': { target: proxyTarget, changeOrigin: false } } }
        : undefined
});
