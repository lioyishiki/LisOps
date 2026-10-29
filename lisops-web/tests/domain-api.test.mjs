// 领域 API 回归：约束结构整理后关键的版本、秘密、编码和异步失败行为。
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { compileScript, parse } from '@vue/compiler-sfc';
import ts from 'typescript';
import * as vue from 'vue';
import { createServer } from 'vite';
import { apiModuleFactory } from './api-module.mjs';

let compiler;
let client;
let factories;
let pageRange;
let responseGeneration;
let metricsViewScript;
let metricDisplay;
let operation;

/** 加载真实查询编码和领域模块，仅替换传输以观察协议映射。 */
before(async () => {
  compiler = await createServer({ configFile: false, root: fileURLToPath(new URL('..', import.meta.url)), logLevel: 'error', server: { middlewareMode: true, hmr: false, ws: false }, appType: 'custom' });
  client = await compiler.ssrLoadModule('/src/api/client.ts');
  const domains = ['hosts', 'groups', 'agents', 'credentials', 'grants', 'identity', 'metrics', 'alerts', 'evidence'];
  factories = Object.fromEntries(await Promise.all(domains.map(async (domain) => [domain, await apiModuleFactory(new URL(`../src/api/${domain}.ts`, import.meta.url), client)])));
  pageRange = await compiler.ssrLoadModule('/src/composables/page-range.ts');
  responseGeneration = await compiler.ssrLoadModule('/src/composables/response-generation.ts');
  metricDisplay = await compiler.ssrLoadModule('/src/api/metric-display.ts');
  operation = await compiler.ssrLoadModule('/src/composables/operation.ts');
  const filename = fileURLToPath(new URL('../src/views/MetricsView.vue', import.meta.url));
  const { descriptor } = parse(await readFile(filename, 'utf8'), { filename });
  metricsViewScript = ts.transpileModule(compileScript(descriptor, { id: 'metrics-initialization-test' }).content, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 }
  }).outputText;
});

/** 释放模块编译资源，测试不留下浏览器端口或轮询。 */
after(async () => { await compiler.close(); });

/** 记录真实领域模块发出的传输请求，不复制路径生成逻辑。 */
function capture(domain) {
  const requests = [];
  const api = factories[domain](async (...arguments_) => { requests.push(arguments_); return null; });
  return { api, requests };
}

/** 空条件省略，零值保留，非 ASCII 筛选通过统一编码边界。 */
test('asset and agent filters preserve empty and zero query semantics', async () => {
  const hosts = capture('hosts');
  await hosts.api.listHosts({ name: '测试 主机', groupId: '', status: '', page: 0, size: 20, sort: 'name', order: 'asc' });
  assert.equal(hosts.requests[0][1], 'HostPage');
  const query = new URLSearchParams(hosts.requests[0][0].split('?')[1]);
  assert.equal(query.get('name'), '测试 主机');
  assert.equal(query.get('page'), '0');
  assert.equal(query.has('groupId'), false);
  assert.equal(query.has('status'), false);
  const agents = capture('agents');
  await agents.api.listAgents({ status: '', page: 2, size: 10 });
  assert.deepEqual(agents.requests, [['/agents?page=2&size=10', 'AgentPage']]);
});

/** 版本零和显式 null 分组都不能因清理空值而丢失。 */
test('asset and group mutations retain optimistic versions and explicit ungrouping', async () => {
  const hosts = capture('hosts');
  const selection = { hosts: [{ id: 'host', version: 0 }], groupId: null };
  await hosts.api.deleteHost('host', 0);
  await hosts.api.moveHostsToGroup(selection);
  assert.deepEqual(hosts.requests, [
    ['/hosts/host?version=0', 'NullResult', { method: 'DELETE' }],
    ['/hosts/batch-group', 'NullResult', { method: 'POST', body: selection }]
  ]);
  const groups = capture('groups');
  await groups.api.deleteHostGroup('group', 0);
  await groups.api.listGroupMembers('group', { page: 2, size: 10 });
  assert.deepEqual(groups.requests, [
    ['/host-groups/group?version=0', 'NullResult', { method: 'DELETE' }],
    ['/host-groups/group/members?page=2&size=10', 'HostPage']
  ]);
});

/** 范围授权显式提交空主体，不能因对象清理改变二选一合同。 */
test('host grants preserve the explicit null subject and deletion scope', async () => {
  const grants = capture('grants');
  await grants.api.createHostGrant('host', { userId: 'user', roleId: null });
  await grants.api.deleteHostGrant('host', 'grant');
  assert.deepEqual(grants.requests, [
    ['/hosts/host/grants', 'HostGrant', { method: 'POST', body: { userId: 'user', roleId: null } }],
    ['/hosts/host/grants/grant', 'NullResult', { method: 'DELETE' }]
  ]);
});

/** 元数据、秘密签发和撤销必须保持不同响应合同与写请求体。 */
test('credential endpoints keep one-time issuance separate from metadata reads and revocation', async () => {
  const credentials = capture('credentials');
  await credentials.api.listHostCredentials('host', { page: 1, size: 10 });
  await credentials.api.issueHostCredential('host');
  await credentials.api.revokeHostCredential('host', 'credential');
  assert.deepEqual(credentials.requests, [
    ['/hosts/host/registration-credentials?page=1&size=10', 'CredentialPage'],
    ['/hosts/host/registration-credentials', 'IssuedCredential', { method: 'POST', body: {} }],
    ['/hosts/host/registration-credentials/credential', 'CredentialMetadata', { method: 'DELETE' }]
  ]);
});

/** 身份更新不把密码混入普通编辑端点，重置仍走独立服务端动作。 */
test('identity edits and password resets preserve their separate request contracts', async () => {
  const identity = capture('identity');
  await identity.api.updateUser('user', { enabled: false, roleIds: [] });
  await identity.api.resetUserPassword('user', { password: '<SYNTHETIC_NOT_A_REAL_PASSWORD>' });
  assert.deepEqual(identity.requests, [
    ['/users/user', 'User', { method: 'PATCH', body: { enabled: false, roleIds: [] } }],
    ['/users/user/password', 'NullResult', { method: 'POST', body: { password: '<SYNTHETIC_NOT_A_REAL_PASSWORD>' } }]
  ]);
});

/** 所有读取立即并行发出，结果仍按目录与登记归属返回。 */
test('metric series sources query in parallel and retain both source identities', async () => {
  const pending = new Map();
  const metrics = factories.metrics((path) => new Promise((resolve) => pending.set(path, resolve)));
  const sources = metrics.getMetricSeriesSources('host', 'agent');
  assert.deepEqual([...pending.keys()], ['/metrics/catalog', '/hosts/host/metrics/registrations?agentId=agent']);
  pending.get('/hosts/host/metrics/registrations?agentId=agent')(['registered']);
  pending.get('/metrics/catalog')(['catalogued']);
  assert.deepEqual(await sources, { catalog: ['catalogued'], registrations: ['registered'] });
});

/** 任一来源失败都保留原始错误，不能降级为空目录或部分成功。 */
test('metric series sources propagate failure instead of inventing an empty selection', async () => {
  const failure = new client.TransportError();
  const metrics = factories.metrics(async (path) => {
    if (path === '/metrics/catalog') throw failure;
    return [];
  });
  await assert.rejects(metrics.getMetricSeriesSources('host', 'agent'), (caught) => caught === failure);
});

/** 执行真实指标页初始化与错误状态，仅暂停与本用例无关的定时轮询。 */
function metricsViewState(request) {
  const imports = {
    vue, '../api/metrics': factories.metrics(request), '../api/metric-display': metricDisplay,
    '../composables/operation': operation, '../composables/response-generation': responseGeneration,
    '../composables/live-refresh': { useLiveRefresh: () => ({ refresh() {} }) },
    '../composables/session': { useSession: () => ({ can: () => true }) }
  };
  const module = { exports: {} };
  new Function('require', 'module', 'exports', metricsViewScript)((specifier) => {
    if (specifier.endsWith('.vue')) return {};
    assert.ok(specifier in imports, specifier);
    return imports[specifier];
  }, module, module.exports);
  return module.exports.default.setup({}, { expose() {} });
}

for (const firstFailurePath of ['/metrics/catalog', '/hosts/host/metrics/registrations?agentId=agent']) {
  /** 同轮失败仍按原平铺并发顺序展示首个错误，预算错误不能抢先覆盖。 */
  test(`metric initialization preserves simultaneous rejection precedence for ${firstFailurePath}`, async () => {
    const firstFailure = new client.ApiError(403);
    const budgetFailure = new client.ApiError(503);
    const paths = [];
    const state = metricsViewState((path) => {
      paths.push(path);
      if (path === firstFailurePath) return Promise.reject(firstFailure);
      if (path.endsWith('/budget?agentId=agent')) return Promise.reject(budgetFailure);
      return Promise.resolve([]);
    });
    state.agent.value = { id: 'agent', hostId: 'host' };
    await state.setup.execute(state.initialize);
    assert.deepEqual(paths, ['/metrics/catalog', '/hosts/host/metrics/registrations?agentId=agent', '/hosts/host/metrics/budget?agentId=agent']);
    assert.equal(state.setup.failure.value, firstFailure);
    assert.equal(state.setup.pending.value, false);
    assert.equal(state.budget.value, null);
  });
}

/** 规则版本零和不带请求体的动作保持原有协议含义。 */
test('alert actions retain version checks and bodyless mutation semantics', async () => {
  const alerts = capture('alerts');
  await alerts.api.deleteAlertRule('rule', 0);
  await alerts.api.acknowledgeAlert('alert');
  await alerts.api.retryAlertDelivery('alert');
  assert.deepEqual(alerts.requests, [
    ['/alert-rules/rule?version=0', 'NullResult', { method: 'DELETE' }],
    ['/alerts/alert/acknowledge', 'AlertRecord', { method: 'POST' }],
    ['/alerts/alert/delivery-retry', 'AlertDeliveryRetry', { method: 'POST' }]
  ]);
});

/** 用户输入的证据引用始终编码成单个路径段。 */
test('evidence references remain encoded path segments for metadata and content', async () => {
  const evidence = capture('evidence');
  await evidence.api.getEvidenceMetadata('id/with ?#');
  await evidence.api.getEvidenceContent('id/with ?#');
  assert.deepEqual(evidence.requests, [
    ['/evidence/id%2Fwith%20%3F%23', 'EvidenceMetadata'],
    ['/evidence/id%2Fwith%20%3F%23/content', 'EvidenceDocument']
  ]);
});

/** 空页、一页、多页和总数收缩均保留现有末页回退策略。 */
test('page range retains the first empty page and clamps only beyond the last page', () => {
  assert.equal(pageRange.availablePage(1, 0, 20), 1);
  assert.equal(pageRange.availablePage(1, 1, 20), 1);
  assert.equal(pageRange.availablePage(2, 40, 20), 2);
  assert.equal(pageRange.availablePage(3, 40, 20), 2);
  assert.equal(pageRange.availablePage(3, 0, 20), 1);
});

/** 新资源、权威写入和不同组件的代次不能让旧响应重新有效。 */
test('response generations invalidate older reads without crossing component instances', () => {
  const first = responseGeneration.createResponseGeneration();
  const second = responseGeneration.createResponseGeneration();
  const oldRead = first.current();
  assert.equal(first.isCurrent(oldRead), true);
  first.invalidate();
  const currentRead = first.current();
  assert.equal(first.isCurrent(oldRead), false);
  assert.equal(first.isCurrent(currentRead), true);
  assert.equal(second.isCurrent(oldRead), true);
  first.invalidate();
  assert.equal(first.isCurrent(currentRead), false);
});
