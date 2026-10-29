// 可观测合同自检：验证目录登记边界、缺失点语义和诊断JSON校验。
import assert from 'node:assert/strict';
import { before, after, test } from 'node:test';
import { createServer } from 'vite';
import { fileURLToPath } from 'node:url';
let compiler;
let display;
let schema;
let definitions;
let charts;

/** 加载实际前端模块，使用正式合同和格式化函数。 */
before(async () => {
  compiler = await createServer({ configFile: false, root: fileURLToPath(new URL('..', import.meta.url)), logLevel: 'error', server: { middlewareMode: true, hmr: false, ws: false }, appType: 'custom' });
  display = await compiler.ssrLoadModule('/src/api/metric-display.ts');
  schema = await compiler.ssrLoadModule('/src/api/schema.ts');
  definitions = (await compiler.ssrLoadModule('/src/generated/identity-hosts-api.ts')).identitySchemas;
  charts = await compiler.ssrLoadModule('/src/charts/metric-option.ts');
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

/** 旧解释器漏掉的范围、长度、格式、互斥与唯一性现在必须由完整 Schema 执行。 */
test('standard schema keywords reject invalid ranges, formats, overlaps and duplicates', () => {
  const bounded = { type: 'integer', minimum: 1, maximum: 100 };
  for (const valid of [1, 100]) assert.equal(schema.matchesSchema(bounded, valid), true);
  for (const invalid of [0, 101, 1.5, '1']) assert.equal(schema.matchesSchema(bounded, invalid), false);
  const text = { type: 'string', minLength: 2, maxLength: 3 };
  assert.equal(schema.matchesSchema(text, '😀😀'), true);
  for (const invalid of ['', 'x', 'four']) assert.equal(schema.matchesSchema(text, invalid), false);
  assert.equal(schema.matchesSchema({ type: 'string', format: 'uuid' }, 'synthetic-id'), false);
  assert.equal(schema.matchesSchema({ type: 'string', format: 'date-time' }, '2026-02-30T00:00:00Z'), false);
  assert.equal(schema.matchesSchema({ oneOf: [{ type: 'number' }, { type: 'integer' }] }, 1), false);
  assert.equal(schema.matchesSchema({ type: 'array', items: { type: 'string' }, uniqueItems: true }, ['same', 'same']), false);
});

/** 校验不转换、不补默认值、不移除未知字段，并继续拒绝不精确整数。 */
test('schema validation preserves payloads and JavaScript safe integer boundaries', () => {
  const payload = { count: '1', extra: 'must remain' };
  const original = structuredClone(payload);
  assert.equal(schema.matchesSchema({ type: 'object', additionalProperties: false, properties: { count: { type: 'integer', default: 2 } } }, payload), false);
  assert.deepEqual(payload, original);
  const integer = { type: 'integer' };
  for (const valid of [Number.MIN_SAFE_INTEGER, 0, Number.MAX_SAFE_INTEGER]) assert.equal(schema.matchesSchema(integer, valid), true);
  for (const invalid of [Number.MIN_SAFE_INTEGER - 1, Number.MAX_SAFE_INTEGER + 1]) assert.equal(schema.matchesSchema(integer, invalid), false);
});

/** 标准 oneOf 生成类型和运行时合同共同保留用户/角色只能选择一个的授权语义。 */
test('host grant subjects remain exactly one user or role', () => {
  const subject = '11111111-1111-4111-8111-111111111111';
  for (const grant of [{ userId: subject, roleId: null }, { userId: null, roleId: subject }]) assert.equal(schema.matchesSchema(definitions.CreateHostGrant, grant), true);
  for (const grant of [{ userId: subject, roleId: subject }, { userId: null, roleId: null }]) assert.equal(schema.matchesSchema(definitions.CreateHostGrant, grant), false);
});

/** 空、单点、真实零值、恰好双步长、超限缺口和质量标记都不能被绘图适配改变。 */
test('ECharts receives true timestamps, explicit gaps and original point quality', () => {
  const point = (collectedAt, value) => ({ collectedAt, value, logicalPoints: 1, quality: ['BACKFILL'] });
  const points = [point(1000, 0), point(31000, 8), point(61001, 9)];
  assert.deepEqual(charts.metricChartData([], 15), []);
  assert.deepEqual(charts.metricChartData(points.slice(0, 1), 15)[0].value, [1000, 0]);
  const plotted = charts.metricChartData(points, 15);
  assert.deepEqual(plotted.map((entry) => entry.value), [[1000, 0], [31000, 8], [31001, null], [61001, 9]]);
  assert.equal(plotted[3].observation, points[2]);
  assert.deepEqual(plotted[3].observation.quality, ['BACKFILL']);
  const option = charts.metricChartOption({ series: { series: { metric: 'cpu' }, points, unit: 'percent' }, from: 1000, to: 91000, stepSeconds: 15 });
  assert.equal(option.xAxis.type, 'time');
  assert.equal(option.xAxis.min, 1000);
  assert.equal(option.xAxis.max, 91000);
  assert.equal(option.yAxis.scale, true);
  assert.equal(option.series[0].connectNulls, false);
  assert.equal(option.tooltip.renderMode, 'richText');
  assert.equal(option.tooltip.valueFormatter(null), '无观测');
});
