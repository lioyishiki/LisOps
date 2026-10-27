// 可观测合同自检：验证目录登记边界、缺失点语义和诊断JSON校验。
import assert from 'node:assert/strict';
import { before, after, test } from 'node:test';
import { createServer } from 'vite';
import { fileURLToPath } from 'node:url';
let compiler;
let display;
let schema;
let definitions;

/** 加载实际前端模块，使用正式合同和格式化函数。 */
before(async () => {
  compiler = await createServer({ configFile: false, root: fileURLToPath(new URL('..', import.meta.url)), logLevel: 'error', server: { middlewareMode: true, hmr: false }, appType: 'custom' });
  display = await compiler.ssrLoadModule('/src/api/metric-display.ts');
  schema = await compiler.ssrLoadModule('/src/api/schema.ts');
  definitions = (await compiler.ssrLoadModule('/src/generated/identity-hosts-api.ts')).identitySchemas;
});
/** 释放测试编译服务。 */
after(async () => compiler.close());

/** 未登记挂载和网卡不会生成默认root或aggregate系列。 */
test('metric choices require explicit registered dimension mappings', () => {
  const catalog = [{ name: 'cpu', dimensions: [] }, { name: 'disk', dimensions: ['mount'] }, { name: 'network', dimensions: ['device'] }];
  assert.deepEqual(display.metricOptions(catalog, []), [{ metric: 'cpu', dimensions: {} }]);
  assert.deepEqual(display.metricOptions(catalog, [{ dimension: 'mount', alias: 'ops_test' }]), [{ metric: 'cpu', dimensions: {} }, { metric: 'disk', dimensions: { mount: 'ops_test' } }]);
});

/** 空曲线和空实时值合法，未确认数不会被转换成零观测。 */
test('empty confirmed series and missing latest remain explicit', () => {
  const series = { series: { metric: 'lisops_host_cpu_utilization_percent_v1', dimensions: {} }, unit: 'percent', points: [], unconfirmedPoints: 3, latest: null, missingReasons: ['SOURCE_GAP'] };
  assert.equal(schema.matchesSchema(definitions.MetricSeriesResult, series), true);
  assert.equal(schema.matchesSchema(definitions.MetricSeriesResult, { ...series, points: [{ collectedAt: 1, value: null, quality: [], logicalPoints: 1 }] }), false);
  assert.equal(schema.matchesSchema(definitions.MetricChartPoint, { collectedAt: 1, value: Infinity, quality: [], logicalPoints: 1 }), false);
});

/** 接收完整积压状态，超期告警不能因前端旧合同而把合法响应整体拒绝。 */
test('pending receipt budget exposes backlog size and overdue state', () => {
  const backlog = {
    perAgentSeries: 22, perAgentLimit: 100, fleetHostSeries: 22, fleetHostLimit: 15000,
    appReserved: 1000, vmLimit: 20000, pendingRows: 2, pendingRowsLimit: 10000,
    pendingBytes: 4096, oldestPendingAgeSeconds: 901, overduePending: true, newIdentityPaused: false
  };
  assert.equal(schema.matchesSchema(definitions.MetricBudget, backlog), true);
  assert.equal(schema.matchesSchema(definitions.MetricBudget, { ...backlog, pendingBytes: '4096' }), false);
});

/** 诊断工具拒绝任意命令和查询表达式；归档JSON递归支持空值与质量信息。 */
test('typed diagnostics reject execution fields and validate recursive JSON', () => {
  assert.equal(schema.matchesSchema(definitions.DiagnosticQuery, { queryType: 'HOST_SUMMARY', command: 'extra' }), false);
  assert.equal(schema.matchesSchema(definitions.JsonValue, { processes: [{ pid: 1, cpuPercent: null }], quality: [] }), true);
  assert.equal(schema.matchesSchema(definitions.JsonValue, { observed: Number.NaN }), false);
});
