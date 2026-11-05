// 会话恢复回归测试：确认成功登录清理旧全局错误，同时保留后续真实失败提示。
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { after, afterEach, before, beforeEach, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { compileScript, parse } from '@vue/compiler-sfc';
import ts from 'typescript';
import * as vue from 'vue';
import * as vueRouter from 'vue-router';
import * as officialIcons from '@element-plus/icons-vue';
import * as vueUse from '@vueuse/core';
import { createServer } from 'vite';

let compiler;
let client;
let identity;
let application;
let mounted;
let applicationRoutes;
const originals = Object.fromEntries(['fetch', 'document', 'window', 'navigator', 'setInterval', 'clearInterval'].map((key) => [key, Object.getOwnPropertyDescriptor(globalThis, key)]));

/** 编译真实组件；应用外壳与反馈保留模板，表单和列表只挂载其真实脚本。 */
async function component(path, imports, inlineTemplate = false) {
  const filename = fileURLToPath(new URL(path, import.meta.url));
  const { descriptor } = parse(await readFile(filename, 'utf8'), { filename });
  const script = compileScript(descriptor, { id: path, inlineTemplate });
  const compiled = ts.transpileModule(script.content, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 }
  }).outputText;
  const module = { exports: {} };
  new Function('require', 'module', 'exports', compiled)((specifier) => {
    assert.ok(specifier in imports, `Unexpected component import: ${specifier}`);
    return imports[specifier];
  }, module, module.exports);
  return inlineTemplate ? module.exports.default : { ...module.exports.default, render: () => null };
}

/** 加载真实会话、请求与刷新模块，避免在测试里复制错误清理逻辑。 */
before(async () => {
  compiler = await createServer({ configFile: false, root: fileURLToPath(new URL('..', import.meta.url)), logLevel: 'error', server: { middlewareMode: true, hmr: false, ws: false }, appType: 'custom' });
  client = await compiler.ssrLoadModule('/src/api/client.ts');
  identity = (await compiler.ssrLoadModule('/src/composables/session.ts')).useSession();
  const operation = await compiler.ssrLoadModule('/src/composables/operation.ts');
  const session = { useSession: () => identity };
  const feedback = await component('../src/components/OperationFeedback.vue', { vue, '../api/client': client }, true);
  const workspaceNavigation = await component('../src/components/WorkspaceNavigation.vue', {
    vue, '@element-plus/icons-vue': officialIcons
  }, true);
  const shared = { vue, '../api/client': client, '../composables/operation': operation, '../composables/session': session, '../components/OperationFeedback.vue': { default: feedback }, '../components/ValidatedForm.vue': {} };
  const login = await component('../src/views/LoginView.vue', shared);
  const agents = await component('../src/views/AgentsView.vue', {
    ...shared,
    '../components/AgentDetail.vue': {}, '../components/PageControls.vue': {},
    '../api/agent-display': await compiler.ssrLoadModule('/src/api/agent-display.ts'),
    '../api/agents': await compiler.ssrLoadModule('/src/api/agents.ts'),
    '../composables/page-range': await compiler.ssrLoadModule('/src/composables/page-range.ts'),
    '../composables/live-refresh': await compiler.ssrLoadModule('/src/composables/live-refresh.ts')
  });
  const unusedView = { default: { render: () => null } };
  const routesSource = await readFile(fileURLToPath(new URL('../src/router.ts', import.meta.url)), 'utf8');
  const routesCode = ts.transpileModule(routesSource, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
  const routesModule = { exports: {} };
  const routeImports = {
    vue, 'vue-router': vueRouter, './composables/session': session,
    './views/AgentsView.vue': { default: agents }, './views/HostsView.vue': unusedView,
    './views/AuditView.vue': unusedView, './views/GroupsView.vue': unusedView,
    './views/IdentityView.vue': unusedView, './views/MetricsView.vue': unusedView,
    './views/AlertsView.vue': unusedView, './views/EvidenceView.vue': unusedView,
    './views/tasks/TasksView.vue': unusedView, './views/schedules/SchedulePlans.vue': unusedView
  };
  new Function('require', 'module', 'exports', routesCode)((specifier) => {
    assert.ok(specifier in routeImports, `Unexpected router import: ${specifier}`);
    return routeImports[specifier];
  }, routesModule, routesModule.exports);
  applicationRoutes = routesModule.exports;
  application = await component('../src/App.vue', {
    vue, 'vue-router': vueRouter, './router': applicationRoutes,
    '@element-plus/icons-vue': officialIcons, '@vueuse/core': vueUse,
    './composables/operation': operation, './composables/session': session,
    './components/OperationFeedback.vue': { default: feedback },
    './components/WorkspaceNavigation.vue': { default: workspaceNavigation },
    './views/LoginView.vue': { default: login }
  }, true);
});

/** 隔离共享身份与浏览器事件，禁止测试创建真实轮询计时器。 */
beforeEach(() => {
  identity.session.value = null;
  identity.restoring.value = true;
  client.setCsrfToken('');
  Object.defineProperty(globalThis, 'document', { configurable: true, value: Object.assign(new EventTarget(), { hidden: false }) });
  Object.defineProperty(globalThis, 'window', { configurable: true, value: new EventTarget() });
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { onLine: true } });
  globalThis.setInterval = () => 123;
  globalThis.clearInterval = () => {};
});

/** 卸载组件并恢复全局对象，避免会话和事件监听影响其它用例。 */
afterEach(() => {
  mounted?.unmount();
  mounted = undefined;
  identity.session.value = null;
  for (const [key, descriptor] of Object.entries(originals)) {
    if (descriptor) Object.defineProperty(globalThis, key, descriptor);
    else delete globalThis[key];
  }
});

/** 关闭只用于加载模块的 Vite 编译器。 */
after(async () => { await compiler.close(); });

/** 创建满足真实接口合同的响应，包括错误信封所需关联字段。 */
function response(payload, status = 200, requestId = 'synthetic-request') {
  return new Response(JSON.stringify({ code: status === 200 ? 'OK' : 'REJECTED', message: '', data: payload, requestId, traceId: 'synthetic-trace' }), { status, headers: { 'Content-Type': 'application/json' } });
}

/** 在无浏览器宿主上运行真实 Vue 生命周期和应用模板。 */
async function mountApplication() {
  /** 维护宿主父子关系，使应用切换分支时可以正确卸载 Fragment。 */
  function remove(node) {
    if (node.parent) node.parent.children.splice(node.parent.children.indexOf(node), 1);
    node.parent = null;
  }
  const renderer = vue.createRenderer({
    createElement: () => ({ children: [] }), createText: () => ({}), createComment: () => ({}),
    insert(node, parent, anchor) {
      remove(node);
      parent.children.splice(anchor ? parent.children.indexOf(anchor) : parent.children.length, 0, node);
      node.parent = parent;
    },
    remove, setText() {}, setElementText() {}, patchProp() {},
    parentNode: (node) => node.parent,
    nextSibling: (node) => node.parent?.children[node.parent.children.indexOf(node) + 1] ?? null
  });
  const app = renderer.createApp(application);
  const router = applicationRoutes.createApplicationRouter(vueRouter.createMemoryHistory());
  await router.push('/');
  app.use(router);
  // 宿主没有 DOM；按钮替身仅呈现真实外壳插槽与点击事件，路由及业务脚本保持正式实现。
  app.component('ElButton', { setup: (_, { attrs, slots }) => () => vue.h('button', attrs, slots.default?.()) });
  app.component('ElIcon', { setup: (_, { slots }) => () => vue.h('span', slots.default?.()) });
  app.component('ElDrawer', { props: ['modelValue'], setup: (props, { slots }) => () => props.modelValue ? vue.h('aside', slots.default?.()) : null });
  app.mount({ children: [] });
  return app;
}

/** 遍历当前渲染树，包括子组件实际模板输出。 */
function* renderedNodes(node = mounted._instance.subTree) {
  yield node;
  if (node.component) yield* renderedNodes(node.component.subTree);
  if (Array.isArray(node.children)) {
    for (const child of node.children) {
      if (typeof child === 'object' && child !== null) yield* renderedNodes(child);
    }
  }
}

/** 提取按钮实际插槽中的文字，使图标及标签嵌套不影响可见动作的定位。 */
function renderedText(node) {
  if (node.type === vue.Comment) return '';
  if (node.component) return renderedText(node.component.subTree);
  if (typeof node.children === 'string') return node.children;
  return Array.isArray(node.children)
    ? node.children.filter((child) => typeof child === 'object' && child !== null).map(renderedText).join('')
    : '';
}

/** 提取真实模板渲染的告警节点，避免只断言内部状态。 */
function alerts() {
  return [...renderedNodes()].filter((node) => node.props?.role === 'alert');
}

/** 等待请求续体及 Vue 更新队列完成。 */
async function settle() {
  await new Promise((resolve) => setImmediate(resolve));
  await vue.nextTick();
}

/** 走真实登录脚本和正常列表刷新，返回可继续操作的探针页面状态。 */
async function loginAndRefreshAgents() {
  const login = [...renderedNodes()].find((node) => node.component?.type.__name === 'LoginView').component.setupState;
  login.username = 'synthetic-user';
  login.password = '<SYNTHETIC_NOT_A_REAL_PASSWORD>';
  login.submitLogin();
  await settle();
  assert.equal(identity.session.value?.username, 'synthetic-user');
  const navigation = [...renderedNodes()].find((node) => node.type === 'button' && renderedText(node).trim() === '探针连接');
  navigation.props.onClick();
  await settle();
  const agents = [...renderedNodes()].find((node) => node.component?.type.__name === 'AgentsView').component.setupState;
  agents.refresh();
  await settle();
  assert.equal(agents.failure, null);
  assert.equal(agents.stale, false);
  assert.equal(agents.agents.total, 0);
  return agents;
}

/** 注入确定的恢复失败和成功登录/列表响应，所有请求仍经真实合同校验。 */
function sessionTransport() {
  let sessionRequests = 0;
  let agentRequests = 0;
  globalThis.fetch = async (path) => {
    if (path === '/api/v1/auth/session') return response(null, 503, ++sessionRequests === 1 ? 'synthetic-initial-503' : 'synthetic-new-503');
    if (path === '/api/v1/auth/login-nonce') return response({ nonce: 'synthetic-nonce' });
    if (path === '/api/v1/auth/login') return response({ csrfToken: 'synthetic-csrf', permissions: ['host:read'], recoveryGeneration: 'synthetic-generation', userId: '9007199254740993', username: 'synthetic-user' });
    assert.ok(path.startsWith('/api/v1/agents?'), path);
    agentRequests++;
    return response({ items: [], total: 0, page: 1, size: 20 });
  };
  return { agentRequests: () => agentRequests };
}

/** 确认恢复会话的旧 503 横幅在成功登录和正常列表刷新后消失。 */
test('successful login and agent refresh remove the initial session recovery error', async () => {
  const requests = sessionTransport();
  mounted = await mountApplication();
  await settle();
  assert.equal(alerts().length, 1);
  assert.equal(alerts()[0].children[1].children, '请求编号：synthetic-initial-503');
  await loginAndRefreshAgents();
  assert.equal(requests.agentRequests(), 2);
  assert.equal(alerts().length, 0);
});

/** 确认已登录后的新身份刷新错误仍展示，且不被独立列表成功刷新掩盖。 */
test('a new identity refresh failure remains visible after a successful agent refresh', async () => {
  sessionTransport();
  mounted = await mountApplication();
  await settle();
  const agents = await loginAndRefreshAgents();
  const refresh = [...renderedNodes()].find((node) => node.type === 'button' && renderedText(node).trim() === '刷新身份');
  await refresh.props.onClick();
  await settle();
  assert.equal(alerts().length, 1);
  assert.equal(alerts()[0].children[1].children, '请求编号：synthetic-new-503');
  agents.refresh();
  await settle();
  assert.equal(agents.failure, null);
  assert.equal(alerts().length, 1);
  assert.equal(alerts()[0].children[1].children, '请求编号：synthetic-new-503');
});

/** 分组导航只展示当前身份可访问的入口，权限收回后同时移除空分组。 */
test('navigation groups hide unauthorized entries and disappear when their permissions are revoked', async () => {
  const taskIdentity = {
    csrfToken: 'synthetic-csrf', permissions: ['task:read'], recoveryGeneration: 'synthetic-generation',
    userId: '9007199254740993', username: 'synthetic-task-user'
  };
  globalThis.fetch = async (path) => {
    assert.equal(path, '/api/v1/auth/session');
    return response(taskIdentity);
  };
  mounted = await mountApplication();
  await settle();
  const navigation = [...renderedNodes()].find((node) => node.type === 'nav' && node.props?.['aria-label'] === '工作台导航');
  assert.deepEqual(
    [...renderedNodes(navigation)].filter((node) => node.type === 'h2').map(renderedText),
    ['任务自动化']
  );
  assert.deepEqual(
    [...renderedNodes(navigation)].filter((node) => node.type === 'button').map(renderedText),
    ['受控任务', '定时巡检']
  );
  identity.session.value = { ...taskIdentity, permissions: [] };
  await settle();
  assert.equal([...renderedNodes()].filter((node) => node.type === 'h2').length, 0);
  const updatedNavigation = [...renderedNodes()].find((node) => node.type === 'nav' && node.props?.['aria-label'] === '工作台导航');
  assert.equal([...renderedNodes(updatedNavigation)].filter((node) => node.type === 'button').length, 0);
});

/** 真实内存路由保留直达 URL、返回历史，并拒绝权限收回后的业务页面。 */
test('router preserves direct links and history while enforcing current permissions', async () => {
  identity.restoring.value = false;
  identity.session.value = { permissions: ['host:read', 'metric:read'] };
  const router = applicationRoutes.createApplicationRouter(vueRouter.createMemoryHistory());
  await router.push('/metrics');
  assert.equal(router.currentRoute.value.name, 'metrics');
  await router.push('/agents');
  const returned = new Promise((resolve) => router.afterEach(() => resolve()));
  router.back();
  await returned;
  assert.equal(router.currentRoute.value.name, 'metrics');
  identity.session.value = { permissions: ['host:read'] };
  await router.push('/metrics?recheck=1');
  assert.equal(router.currentRoute.value.name, 'hosts');
  identity.session.value = { permissions: [] };
  await router.push('/audit');
  assert.equal(router.currentRoute.value.name, 'empty');
  identity.session.value = { permissions: ['task:read'] };
  await router.push('/tasks?taskId=903556840850362368');
  assert.equal(router.currentRoute.value.name, 'tasks');
  assert.equal(router.currentRoute.value.query.taskId, '903556840850362368');
  await router.push('/schedules');
  assert.equal(router.currentRoute.value.name, 'schedules');
  identity.session.value = { permissions: [] };
  await router.push('/tasks');
  assert.equal(router.currentRoute.value.name, 'empty');
});
