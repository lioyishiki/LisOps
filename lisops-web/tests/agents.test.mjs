import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { after, afterEach, before, beforeEach, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { compileScript, parse } from '@vue/compiler-sfc';
import ts from 'typescript';
import * as vue from 'vue';
import { createServer } from 'vite';

let compiler;
let client;
let display;
let live;
let operation;
let componentScript;
let mounted;
let tick;
let timerCleared;
const originals = Object.fromEntries(['document', 'window', 'navigator', 'setInterval', 'clearInterval', 'setTimeout'].map((key) => [key, Object.getOwnPropertyDescriptor(globalThis, key)]));

before(async () => {
  compiler = await createServer({ configFile: false, root: fileURLToPath(new URL('..', import.meta.url)), logLevel: 'error', server: { middlewareMode: true, hmr: false }, appType: 'custom' });
  client = await compiler.ssrLoadModule('/src/api/client.ts');
  display = await compiler.ssrLoadModule('/src/api/agent-display.ts');
  live = await compiler.ssrLoadModule('/src/composables/live-refresh.ts');
  operation = await compiler.ssrLoadModule('/src/composables/operation.ts');
  const filename = fileURLToPath(new URL('../src/components/AgentDetail.vue', import.meta.url));
  const { descriptor } = parse(await readFile(filename, 'utf8'), { filename });
  componentScript = ts.transpileModule(compileScript(descriptor, { id: 'agent-detail-test' }).content, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
});
beforeEach(() => {
  tick = undefined;
  timerCleared = false;
  Object.defineProperty(globalThis, 'document', { configurable: true, value: Object.assign(new EventTarget(), { hidden: false }) });
  Object.defineProperty(globalThis, 'window', { configurable: true, value: new EventTarget() });
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { onLine: true } });
  globalThis.setInterval = (callback, delay) => { assert.equal(delay, 10_000); tick = callback; return 123; };
  globalThis.clearInterval = (timer) => { assert.equal(timer, 123); timerCleared = true; };
});
afterEach(() => {
  mounted?.unmount();
  mounted = undefined;
  for (const [key, descriptor] of Object.entries(originals)) {
    if (descriptor) Object.defineProperty(globalThis, key, descriptor);
    else delete globalThis[key];
  }
});
after(async () => { await compiler.close(); });

function mount(component) {
  const reference = vue.shallowRef(null);
  const renderer = vue.createRenderer({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => null, nextSibling: () => null });
  const app = renderer.createApp({ render: () => vue.h(component, { ref: reference, agentId: 'synthetic-agent' }) });
  app.mount({});
  return { state: reference.value.$.setupState, unmount: () => app.unmount() };
}
async function settle() {
  await new Promise((resolve) => setImmediate(resolve));
  await vue.nextTick();
}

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

function detailComponent(request) {
  const imports = {
    vue, '../api/agent-display': display, '../api/client': { ...client, request },
    '../composables/live-refresh': live, '../composables/operation': operation,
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
