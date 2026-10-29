// 探针界面回归测试：验证刷新陈旧标记、旧响应隔离及身份秘密展示生命周期。
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { after, afterEach, before, beforeEach, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { compileScript, parse } from '@vue/compiler-sfc';
import ts from 'typescript';
import * as vue from 'vue';
import { createServer } from 'vite';
import { apiModuleFactory } from './api-module.mjs';

let compiler;
let client;
let display;
let live;
let operation;
let agentsApi;
let responseGeneration;
let componentScript;
let mounted;
let tick;
let timerCleared;
const originals = Object.fromEntries(['document', 'window', 'navigator', 'setInterval', 'clearInterval', 'setTimeout'].map((key) => [key, Object.getOwnPropertyDescriptor(globalThis, key)]));

/** 加载真实请求、刷新和详情组件实现供回归用例调用。 */
before(async () => {
  compiler = await createServer({ configFile: false, root: fileURLToPath(new URL('..', import.meta.url)), logLevel: 'error', server: { middlewareMode: true, hmr: false, ws: false }, appType: 'custom' });
  client = await compiler.ssrLoadModule('/src/api/client.ts');
  display = await compiler.ssrLoadModule('/src/api/agent-display.ts');
  live = await compiler.ssrLoadModule('/src/composables/live-refresh.ts');
  operation = await compiler.ssrLoadModule('/src/composables/operation.ts');
  agentsApi = await apiModuleFactory(new URL('../src/api/agents.ts', import.meta.url), client);
  responseGeneration = await compiler.ssrLoadModule('/src/composables/response-generation.ts');
  const filename = fileURLToPath(new URL('../src/components/AgentDetail.vue', import.meta.url));
  const { descriptor } = parse(await readFile(filename, 'utf8'), { filename });
  componentScript = ts.transpileModule(compileScript(descriptor, { id: 'agent-detail-test' }).content, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
});
/** 建立隔离的可见性与网络环境，并接管轮询计时器。 */
beforeEach(() => {
  tick = undefined;
  timerCleared = false;
  Object.defineProperty(globalThis, 'document', { configurable: true, value: Object.assign(new EventTarget(), { hidden: false }) });
  Object.defineProperty(globalThis, 'window', { configurable: true, value: new EventTarget() });
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { onLine: true } });
  globalThis.setInterval = (callback, delay) => { assert.equal(delay, 10_000); tick = callback; return 123; };
  globalThis.clearInterval = (timer) => { assert.equal(timer, 123); timerCleared = true; };
});
/** 卸载组件并恢复全部浏览器全局对象和计时器。 */
afterEach(() => {
  mounted?.unmount();
  mounted = undefined;
  for (const [key, descriptor] of Object.entries(originals)) {
    if (descriptor) Object.defineProperty(globalThis, key, descriptor);
    else delete globalThis[key];
  }
});
/** 关闭用于加载真实模块的 Vite 服务器。 */
after(async () => { await compiler.close(); });

/** 用无 DOM 渲染器挂载真实组件，并返回状态与卸载入口。 */
function mount(component) {
  const reference = vue.shallowRef(null);
  const renderer = vue.createRenderer({ createComment: () => ({}), /* 无 DOM 测试渲染器的插入占位实现。 */ insert() {}, /* 无 DOM 测试渲染器的移除占位实现。 */ remove() {}, parentNode: () => null, nextSibling: () => null });
  const app = renderer.createApp({ render: () => vue.h(component, { ref: reference, agentId: 'synthetic-agent' }) });
  app.mount({});
  return { state: reference.value.$.setupState, unmount: () => app.unmount() };
}
/** 等待异步操作及 Vue 更新队列完成。 */
async function settle() {
  await new Promise((resolve) => setImmediate(resolve));
  await vue.nextTick();
}

/** 确认慢刷新只标记陈旧，不改写服务端权威在线状态。 */
test('a slow refresh marks existing data stale without changing the authoritative server status', async () => {
  let slowTimeout;
  globalThis.setTimeout = (callback, delay) => { assert.equal(delay, 5_000); slowTimeout = callback; return 234; };
  let completeRefresh;
  let calls = 0;
  mounted = mount({ setup: () => live.useLiveRefresh(async () => {
    calls++;
    if (calls > 1) await new Promise((resolve) => { completeRefresh = resolve; });
  }), render: () => null });
  await settle();
  assert.equal(mounted.state.stale, false);
  tick();
  assert.equal(mounted.state.pending, true);
  slowTimeout();
  assert.equal(mounted.state.stale, true);
  completeRefresh();
  await settle();
  assert.equal(mounted.state.stale, false);
});

/** 确认离线和失败标记陈旧，重连刷新，卸载后停止轮询。 */
test('offline and failed refresh mark data stale; reconnect refreshes and unmount cancels polling', async () => {
  let calls = 0;
  let reject = false;
  mounted = mount({ setup: () => live.useLiveRefresh(async () => { calls++; if (reject) throw new client.TransportError(); }), render: () => null });
  await settle();
  assert.equal(mounted.state.stale, false);
  navigator.onLine = false;
  window.dispatchEvent(new Event('offline'));
  assert.equal(mounted.state.stale, true);
  tick();
  await settle();
  assert.equal(calls, 1);
  navigator.onLine = true;
  reject = true;
  window.dispatchEvent(new Event('online'));
  await settle();
  assert.equal(mounted.state.stale, true);
  assert.ok(mounted.state.failure instanceof client.TransportError);
  reject = false;
  tick();
  await settle();
  assert.equal(mounted.state.stale, false);
  mounted.unmount();
  mounted = undefined;
  assert.equal(timerCleared, true);
  window.dispatchEvent(new Event('online'));
  await settle();
  assert.equal(calls, 3);
});

/** 确认隐藏期间完成的请求保持陈旧，直到可见刷新完成。 */
test('a refresh completing while hidden keeps data stale until a visible refresh completes', async () => {
  let completeRefresh;
  let calls = 0;
  mounted = mount({ setup: () => live.useLiveRefresh(async () => {
    calls++;
    if (calls === 2) await new Promise((resolve) => { completeRefresh = resolve; });
  }), render: () => null });
  await settle();
  tick();
  document.hidden = true;
  document.dispatchEvent(new Event('visibilitychange'));
  assert.equal(mounted.state.stale, true);
  completeRefresh();
  await settle();
  assert.equal(mounted.state.stale, true);
  document.hidden = false;
  document.dispatchEvent(new Event('visibilitychange'));
  await settle();
  assert.equal(calls, 3);
  assert.equal(mounted.state.stale, false);
});

/** 为真实探针详情组件注入可控传输，保留其状态与生命周期逻辑。 */
function detailComponent(request) {
  const imports = {
    vue, '../api/agent-display': display, '../api/agents': agentsApi(request),
    '../composables/live-refresh': live, '../composables/operation': operation,
    '../composables/response-generation': responseGeneration,
    '../composables/session': { useSession: () => ({ can: () => true }) }
  };
  const module = { exports: {} };
  new Function('require', 'module', 'exports', componentScript)((specifier) => {
    if (specifier.endsWith('.vue')) return {};
    assert.ok(specifier in imports, specifier);
    return imports[specifier];
  }, module, module.exports);
  return { ...module.exports.default, render: () => null };
}

for (const mutation of ['rename', 'revokeIdentity']) {
  /** 确认较早轮询不能覆盖已完成的改名或吊销响应。 */
  test(`an older poll cannot overwrite the completed ${mutation} response`, async () => {
    let completePoll;
    let getCalls = 0;
    const onlineAgent = { id: 'synthetic-agent', name: 'example', status: 'ONLINE' };
    const changedAgent = mutation === 'rename'
      ? { ...onlineAgent, name: 'updated' }
      : { ...onlineAgent, status: 'REVOKED' };
    mounted = mount(detailComponent(async (_path, schema, options) => {
      assert.equal(schema, 'Agent');
      if (options?.method) return changedAgent;
      if (++getCalls === 2) return await new Promise((resolve) => { completePoll = resolve; });
      return onlineAgent;
    }));
    await settle();
    tick();
    mounted.state[mutation]();
    await settle();
    assert.deepEqual(mounted.state.agent, changedAgent);
    completePoll(onlineAgent);
    await settle();
    assert.deepEqual(mounted.state.agent, changedAgent);
  });
}

/** 确认身份轮换后的刷新结果不会被旧轮询覆盖。 */
test('an older poll cannot overwrite the refresh following identity rotation', async () => {
  let completePoll;
  let getCalls = 0;
  const onlineAgent = { id: 'synthetic-agent', name: 'example', status: 'ONLINE' };
  const rotatedAgent = { ...onlineAgent, status: 'OFFLINE' };
  mounted = mount(detailComponent(async (_path, schema) => {
    if (schema === 'AgentIdentity') return { agentId: onlineAgent.id, credential: '<SYNTHETIC_NOT_A_REAL_CREDENTIAL>', recoveryGeneration: 'synthetic' };
    assert.equal(schema, 'Agent');
    getCalls++;
    if (getCalls === 2) return await new Promise((resolve) => { completePoll = resolve; });
    return getCalls === 1 ? onlineAgent : rotatedAgent;
  }));
  await settle();
  tick();
  mounted.state.rotateIdentity();
  await settle();
  assert.deepEqual(mounted.state.agent, rotatedAgent);
  completePoll(onlineAgent);
  await settle();
  assert.deepEqual(mounted.state.agent, rotatedAgent);
});

for (const invalidation of ['hidden', 'pagehide', 'unmount']) {
  /** 确认页面隐藏、离开或卸载后，延迟轮换结果无法恢复秘密。 */
  test(`delayed rotated identity stays hidden after ${invalidation}`, async () => {
    let resolveIdentity;
    const identity = new Promise((resolve) => { resolveIdentity = resolve; });
    mounted = mount(detailComponent(async (_path, schema) => {
      if (schema === 'AgentIdentity') return identity;
      assert.equal(schema, 'Agent');
      return { id: 'synthetic-agent', name: 'example', status: 'OFFLINE' };
    }));
    await settle();
    mounted.state.rotateIdentity();
    if (invalidation === 'hidden') {
      document.hidden = true;
      document.dispatchEvent(new Event('visibilitychange'));
      document.hidden = false;
    }
    if (invalidation === 'pagehide') window.dispatchEvent(new Event('pagehide'));
    const state = mounted.state;
    if (invalidation === 'unmount') { mounted.unmount(); mounted = undefined; }
    resolveIdentity({ agentId: 'synthetic-agent', credential: '<SYNTHETIC_NOT_A_REAL_CREDENTIAL>', recoveryGeneration: 'synthetic' });
    await settle();
    assert.equal(state.issued, null);
    assert.equal(state.pending, false);
  });
}
