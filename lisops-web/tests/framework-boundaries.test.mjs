// 框架边界回归：真实 ESLint 规则阻止页面绕开领域接口，标准合同工具保留严格对象策略。
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { test } from 'node:test';
import { ESLint } from 'eslint';

const root = fileURLToPath(new URL('..', import.meta.url));
const linter = new ESLint({ cwd: root });

/** 类型合同和领域方法可供页面使用，底层错误类型也不被误禁。 */
test('ESLint permits domain methods and type-only generated imports', async () => {
  const [checked] = await linter.lintText("import { listHosts } from '../api/hosts'; import { ApiError } from '../api/client'; import type { Host } from '../generated/identity-hosts-api'; const hosts: Host[] = []; void [listHosts, ApiError, hosts];", { filePath: 'src/views/BoundaryFixture.ts' });
  assert.deepEqual(checked.messages, []);
});

/** 请求拼装、运行时合同和持久凭据必须触发真实静态门禁。 */
test('ESLint rejects raw requests, runtime schemas, fetch and browser persistence', async () => {
  for (const source of [
    "import { request } from '../api/client'; void request;",
    "import { identitySchemas } from '../generated/identity-hosts-api'; void identitySchemas;",
    "import { matchesSchema } from '../api/schema'; void matchesSchema;",
    "void fetch('/api/v1/hosts');", "void window.fetch('/api/v1/hosts');",
    "void localStorage;", "void window.sessionStorage;", "void globalThis.localStorage;"
  ]) {
    const [checked] = await linter.lintText(source, { filePath: 'src/views/BoundaryFixture.ts' });
    assert.ok(checked.messages.some((message) => message.ruleId?.startsWith('no-restricted-')), source);
  }
});

/** Python 入口保留嵌套对象和 required 字段的项目策略，通用约束仍由 Ajv 执行。 */
test('the standard contract tool preserves nested strict-object rules and schema constraints', () => {
  const program = `import sys
sys.path.insert(0, '../scripts')
from contracts_openapi import ContractError, check_schema, validate_instance
document = {'components': {'schemas': {}}}
for schema in [
 {'type': 'array', 'items': {'type': 'object', 'properties': {}}},
 {'type': 'object', 'additionalProperties': False, 'required': ['missing'], 'properties': {}}
]:
 try:
  check_schema(document, schema)
 except ContractError:
  pass
 else:
  raise AssertionError('strict response policy was lost')
check_schema(document, {'type': 'object', 'additionalProperties': False, 'properties': {'count': {'type': 'integer', 'minimum': 1}}})
try:
 validate_instance(document, {'type': 'integer', 'minimum': 1}, 0)
except ContractError:
 pass
else:
 raise AssertionError('standard minimum constraint was lost')
`;
  const checked = spawnSync('python', ['-c', program], { cwd: root, encoding: 'utf8' });
  assert.equal(checked.status, 0, checked.stderr);
});
