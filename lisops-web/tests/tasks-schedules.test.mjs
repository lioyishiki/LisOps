// 任务与巡检回归使用真实领域路径、生成合同和Vue模板，不复制业务实现。
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { createServer } from 'vite';
import { compileScript, parse } from '@vue/compiler-sfc';
import { renderToString } from '@vue/server-renderer';
import * as vue from 'vue';
import ts from 'typescript';
import { apiModuleFactory } from './api-module.mjs';

let compiler;
let client;
let schemas;
let validation;
let taskFactory;
let scheduleFactory;

/** 加载生产统一边界和领域模块，测试只替换外部传输。 */
before(async () => {
  compiler = await createServer({ configFile: false, root: fileURLToPath(new URL('..', import.meta.url)), logLevel: 'error', server: { middlewareMode: true, hmr: false, ws: false }, appType: 'custom' });
  client = await compiler.ssrLoadModule('/src/api/client.ts');
  schemas = (await compiler.ssrLoadModule('/src/generated/identity-hosts-api.ts')).identitySchemas;
  validation = await compiler.ssrLoadModule('/src/api/schema.ts');
  taskFactory = await apiModuleFactory(new URL('../src/api/tasks.ts', import.meta.url), client);
  scheduleFactory = await apiModuleFactory(new URL('../src/api/schedules.ts', import.meta.url), client);
});
/** 停止编译服务，不留下端口或轮询。 */
after(async () => { await compiler.close(); });

/** 同一创建幂等键、版本和取消/复核原因必须穿过真实领域方法，不在浏览器重建状态。 */
test('task mutations retain idempotency, optimistic version and separate decisions', async () => {
  const calls = []; const api = taskFactory(async (...args) => { calls.push(args); return null; });
  const id = '903556840850362368';
  const create = { hostId: id, commandId: 'id', parameters: { args: [] }, timeoutSeconds: 30, idempotencyKey: 'intent-0001' };
  await api.createTask(create); await api.approveTask(id, { version: 0, reason: '独立审批' });
  await api.cancelTask(id, { version: 1, reason: '请求终止' }); await api.reviewTask(id, { version: 2, conclusion: '记录事实' });
  await api.retryTaskDelivery(id, { version: 3, reason: '消息拓扑已修复' });
  await api.retryTask(id, { version: 4, idempotencyKey: 'retry-intent-0001', reason: '明确申请新任务' });
  assert.deepEqual(calls, [
    ['/tasks', 'TaskRecord', { method: 'POST', body: create }],
    [`/tasks/${id}/approve`, 'TaskRecord', { method: 'POST', body: { version: 0, reason: '独立审批' } }],
    [`/tasks/${id}/cancel`, 'TaskRecord', { method: 'POST', body: { version: 1, reason: '请求终止' } }],
    [`/tasks/${id}/review`, 'TaskRecord', { method: 'POST', body: { version: 2, conclusion: '记录事实' } }],
    [`/tasks/${id}/delivery/retry`, 'TaskRecord', { method: 'POST', body: { version: 3, reason: '消息拓扑已修复' } }],
    [`/tasks/${id}/retry`, 'TaskRecord', { method: 'POST', body: { version: 4, idempotencyKey: 'retry-intent-0001', reason: '明确申请新任务' } }]
  ]);
  await api.getTaskOutput(id, -1);
  assert.deepEqual(calls.at(-1), [`/tasks/${id}/output?afterSequence=-1`, 'TaskOutputChunks']);
});

/** 预览、审批和启停是不同动作；零版本与明确false不能被条件清理掉。 */
test('schedule operations preserve pure preview and exact finite approval', async () => {
  const calls = []; const api = scheduleFactory(async (...args) => { calls.push(args); return null; });
  const id = '903556840850362368'; const preview = { cron: '0 * * * * ?', zoneId: 'Asia/Shanghai' };
  const approval = { version: 0, planHash: 'a'.repeat(64), windowStart: '2026-11-04T00:00:00Z', windowEnd: '2026-11-04T01:00:00Z', expiresAt: '2026-11-04T01:00:00Z', scheduledAtUtc: null };
  await api.previewSchedule(preview); await api.approveSchedulePlan(id, approval);
  await api.enableSchedulePlan(id, { version: 0, enabled: false }); await api.deleteSchedulePlan(id, 0);
  assert.deepEqual(calls, [
    ['/schedules/preview', 'SchedulePreview', { method: 'POST', body: preview }],
    [`/schedules/${id}/approvals`, 'ScheduleApproval', { method: 'POST', body: approval }],
    [`/schedules/${id}/enabled`, 'SchedulePlan', { method: 'PUT', body: { version: 0, enabled: false } }],
    [`/schedules/${id}?version=0`, 'NullResult', { method: 'DELETE' }]
  ]);
});

/** 恢复代际、摘要、任意命令路径和无限窗口以外的策略不能夹带进入创建合同。 */
test('generated mutation schemas reject client-forged authority and unsupported policies', () => {
  const create = { hostId: '903556840850362368', commandId: 'id', parameters: { args: [] }, timeoutSeconds: 30, idempotencyKey: 'intent-0001' };
  assert.equal(validation.matchesSchema(schemas.TaskCreate, create), true);
  for (const extra of [{ recoveryGeneration: 'forged' }, { commandHash: 'forged' }, { executable: '/bin/sh' }])
    assert.equal(validation.matchesSchema(schemas.TaskCreate, { ...create, ...extra }), false);
  assert.equal(validation.matchesSchema(schemas.TaskCreate, { ...create, hostId: 903556840850362368 }), false);
  const configuration = { name: '巡检', hostIds: [create.hostId], commandId: 'id', parameters: { args: [] }, timeoutSeconds: 30,
    cron: '0 * * * * ?', zoneId: 'Asia/Shanghai', tzdbVersion: '2026a', misfirePolicy: 'SKIP', overlapPolicy: 'SKIP', approvalPolicy: 'EACH_RUN' };
  assert.equal(validation.matchesSchema(schemas.SchedulePlanWrite, { configuration, version: 0 }), true);
  assert.equal(validation.matchesSchema(schemas.SchedulePlanWrite, { configuration, version: 0, ownerId: create.hostId }), false);
  assert.equal(validation.matchesSchema(schemas.SchedulePlanWrite, { configuration: { ...configuration, overlapPolicy: 'QUEUE' }, version: 0 }), false);
});

/** 编译真实任务详情模板，SSR仅替换生命周期读取和外部API。 */
async function taskDetailHtml(task, chunks, permissions = []) {
  const filename = fileURLToPath(new URL('../src/views/tasks/TaskDetail.vue', import.meta.url));
  const { descriptor } = parse(await readFile(filename, 'utf8'), { filename });
  const compiled = ts.transpileModule(compileScript(descriptor, { id: 'task-detail-behavior', inlineTemplate: true }).content, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
  const imports = {
    vue,
    '../../api/tasks': { getTask: async () => task, getTaskEvents: async () => [], getTaskOutput: async () => chunks },
    '../../composables/session': { useSession: () => ({ can: (action) => permissions.includes(action), session: vue.ref({ userId: '2' }) }) },
    '../../composables/operation': { useOperation: () => ({ pending: vue.ref(false), failure: vue.ref(null), execute: async (job) => job() }) },
    '../../composables/live-refresh': { useLiveRefresh: (load) => { vue.onServerPrefetch(load); return { pending: vue.ref(false), failure: vue.ref(null), stale: vue.ref(false), refresh: () => {} }; } },
    '../../components/DialogPanel.vue': { default: { setup: (_, { slots }) => () => vue.h('section', slots.default?.()) } },
    '../../components/OperationFeedback.vue': { default: { render: () => null } }
  };
  const module = { exports: {} };
  new Function('require', 'module', 'exports', compiled)((specifier) => { assert.ok(specifier in imports, specifier); return imports[specifier]; }, module, module.exports);
  const app = vue.createSSRApp(module.exports.default, { taskId: task.id });
  app.component('el-button', { setup: (_, { slots }) => () => vue.h('button', slots.default?.()) });
  app.component('el-input', { render: () => vue.h('textarea') });
  return renderToString(app);
}

/** 超时和取消请求不能误报未执行；未知结果、截断和文本转义必须实际出现在模板输出。 */
test('task detail exposes unknown effects and truncation while escaping command output', async () => {
  const task = { id: '1', hostId: '3', ownerId: '2', commandId: 'id', status: 'TIMED_OUT', attempt: 1, version: 2,
    requiresManualReview: true, reviewReason: '连接中断，尚无终止证明', cancelRequested: true, executionReleased: false,
    deadline: null, sourcePlanId: null, truncated: true, outputBytes: 1048576 };
  const html = await taskDetailHtml(task, [{ attempt: 1, sequence: 0, stream: 'stdout', text: '<script>marker</script>', truncated: false }]);
  assert.match(html, /执行结果未知/); assert.match(html, /尚无终止证明/); assert.match(html, /已请求取消/);
  assert.match(html, /输出已截断/); assert.match(html, /&lt;script&gt;marker&lt;\/script&gt;/); assert.doesNotMatch(html, /<script>marker/);
});

/** 未知执行不能重新申请；恢复消息与新任务申请在真实模板中保持不同前提和说明。 */
test('task detail separates delivery recovery from a safely terminated new application', async () => {
  const task = { id: '1', ownerId: '3', hostId: '4', commandId: 'id', status: 'TIMED_OUT', attempt: 1, version: 0,
    requiresManualReview: true, cancelRequested: false, executionReleased: false, truncated: false, outputBytes: 0 };
  const permissions = ['task:approve', 'task:create'];
  assert.doesNotMatch(await taskDetailHtml(task, [], permissions), /重新申请<|恢复未发布消息</);
  const safe = await taskDetailHtml({ ...task, requiresManualReview: false, executionReleased: true, retryOfTaskId: '9', retryOfAttempt: 1 }, [], permissions);
  assert.match(safe, /重新申请</); assert.match(safe, /新申请仍须独立审批/); assert.match(safe, /重新申请来源：任务 9/);
  assert.doesNotMatch(safe, /恢复未发布消息</);
  const queued = await taskDetailHtml({ ...task, status: 'QUEUED', requiresManualReview: false }, [], permissions);
  assert.match(queued, /恢复未发布消息</); assert.doesNotMatch(queued, /重新申请</);
  const unapproved = await taskDetailHtml({ ...task, status: 'CREATED' }, [], permissions);
  assert.doesNotMatch(unapproved, /恢复未发布消息</);
});
