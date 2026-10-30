// API 测试加载器：保留真实领域映射，仅在统一传输边界替换请求。
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import ts from 'typescript';

/** 编译指定领域模块，让组件回归继续断言真实路径、合同名和请求选项。 */
export async function apiModuleFactory(apiUrl, client) {
  const script = ts.transpileModule(await readFile(apiUrl, 'utf8'), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 }
  }).outputText;
  return (request) => {
    const module = { exports: {} };
    new Function('require', 'module', 'exports', script)((specifier) => {
      assert.equal(specifier, './client');
      return { ...client, request };
    }, module, module.exports);
    return module.exports;
  };
}
