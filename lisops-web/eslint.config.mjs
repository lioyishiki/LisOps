// 代码边界检查：页面使用领域 API，浏览器凭据不进入持久存储。
import js from '@eslint/js';
import ts from 'typescript-eslint';
import vue from 'eslint-plugin-vue';

export default ts.config(
  { ignores: ['dist/**', 'node_modules/**', 'src/generated/**'] },
  {
    files: ['src/**/*.{ts,vue}'],
    extends: [js.configs.recommended, ...ts.configs.recommended, ...vue.configs['flat/essential']],
    languageOptions: {
      parserOptions: { parser: ts.parser },
      globals: {
        window: 'readonly',
        document: 'readonly',
        navigator: 'readonly',
        fetch: 'readonly',
        AbortSignal: 'readonly',
        DOMException: 'readonly',
        URL: 'readonly',
        URLSearchParams: 'readonly',
        Blob: 'readonly',
        Element: 'readonly',
        HTMLDialogElement: 'readonly',
        Event: 'readonly',
        PointerEvent: 'readonly',
        setTimeout: 'readonly',
        clearTimeout: 'readonly',
        setInterval: 'readonly',
        clearInterval: 'readonly'
      }
    },
    rules: {
      'no-restricted-globals': [
        'error',
        { name: 'localStorage', message: '凭据和会话只允许保存在内存。' },
        { name: 'sessionStorage', message: '凭据和会话只允许保存在内存。' }
      ],
      'no-restricted-properties': [
        'error',
        ...['window', 'globalThis'].flatMap((object) =>
          ['localStorage', 'sessionStorage'].map((property) => ({
            object,
            property,
            message: '凭据和会话只允许保存在内存。'
          }))
        )
      ],
      'vue/multi-word-component-names': 'off'
    }
  },
  {
    files: ['src/views/**/*.{ts,vue}', 'src/components/**/*.{ts,vue}'],
    rules: {
      'no-restricted-imports': [
        'error',
        {
          patterns: [
            {
              group: ['**/api/client'],
              importNames: ['request', 'queryString', 'setCsrfToken', 'bindSessionExpiry'],
              message: '页面与组件只能调用领域 API。'
            },
            {
              group: ['**/api/schema', '**/generated/*'],
              allowTypeImports: true,
              message: '运行时合同只由 API 边界解释。'
            }
          ]
        }
      ],
      'no-restricted-properties': [
        'error',
        ...['window', 'globalThis'].flatMap((object) =>
          ['fetch', 'localStorage', 'sessionStorage'].map((property) => ({
            object,
            property,
            message: '页面只调用领域 API，会话只留在内存。'
          }))
        )
      ],
      'no-restricted-globals': [
        'error',
        { name: 'fetch', message: '请求必须经过领域 API 与统一认证边界。' },
        { name: 'localStorage', message: '凭据只留在内存。' },
        { name: 'sessionStorage', message: '凭据只留在内存。' }
      ]
    }
  }
);
