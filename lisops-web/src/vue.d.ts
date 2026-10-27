// Vue 单文件组件的类型声明入口，使 TypeScript 能识别组件导入。
declare module '*.vue' {
  import type { DefineComponent } from 'vue';
  const component: DefineComponent;
  export default component;
}
