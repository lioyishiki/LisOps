// 浏览器启动入口：创建 Vue 应用、载入公共样式并挂载根组件。
import { createApp } from 'vue';
import App from './App.vue';
import ElementPlus from 'element-plus';
import zhCn from 'element-plus/es/locale/lang/zh-cn';
import { createApplicationRouter } from './router';
import 'element-plus/dist/index.css';
import './style.css';

createApp(App).use(createApplicationRouter()).use(ElementPlus, { locale: zhCn }).mount('#app');
