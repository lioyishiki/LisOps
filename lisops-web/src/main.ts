// 浏览器启动入口：创建 Vue 应用、载入公共样式并挂载根组件。
import { createApp } from 'vue';
import App from './App.vue';
import './style.css';

createApp(App).mount('#app');
