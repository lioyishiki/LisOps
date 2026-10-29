<script setup lang="ts">
// 主机指标页面：按明确系列和有限时间窗查询 VM 已确认点，保留缺口和质量信息。
import { computed, ref, shallowRef } from 'vue';
import { getMetricBudget, getMetricCatalog, listMetricRegistrations, queryMetrics } from '../api/metrics';
import { metricName, metricOptions, seriesKey } from '../api/metric-display';
import AgentSelector from '../components/AgentSelector.vue';
import MetricChart from '../components/MetricChart.vue';
import MetricRegistrationForm from '../components/MetricRegistrationForm.vue';
import OperationFeedback from '../components/OperationFeedback.vue';
import { useLiveRefresh } from '../composables/live-refresh';
import { useOperation } from '../composables/operation';
import { createResponseGeneration } from '../composables/response-generation';
import { useSession } from '../composables/session';
import type { Agent, MetricBudget, MetricCatalog, MetricQueryResult, MetricRegistrations, MetricAggregation } from '../generated/identity-hosts-api';

const { can } = useSession();
const agent = shallowRef<Agent | null>(null);
const catalog = shallowRef<MetricCatalog>([]);
const registrations = shallowRef<MetricRegistrations>([]);
const budget = shallowRef<MetricBudget | null>(null);
const loaded = shallowRef<{ result: MetricQueryResult; from: number; to: number; step: number } | null>(null);
const selection = ref<string[]>([]);
const windowMinutes = ref(15);
const aggregation = ref<MetricAggregation>('AVG');
const options = computed(() => metricOptions(catalog.value, registrations.value));
const setup = useOperation();
const updates = useLiveRefresh(loadMetrics);
const responses = createResponseGeneration();

/** 切换主机即清除旧结果；迟到响应不能覆盖新主机的数据。 */
function selectAgent(next: Agent | null): void {
  responses.invalidate();
  agent.value = next;
  loaded.value = null;
  registrations.value = [];
  budget.value = null;
  selection.value = [];
  if (next) void setup.execute(initialize);
}

/** 读取目录、登记和预算后选择常用四图，其余系列由用户明确选择。 */
async function initialize(): Promise<void> {
  const current = agent.value;
  const expected = responses.current();
  if (!current) return;
  // 保持原有平铺并发顺序；嵌套聚合会改变同轮多项失败时页面显示的首个错误。
  const [definitions, mappings, quota] = await Promise.all([
    getMetricCatalog(),
    listMetricRegistrations(current.hostId, current.id),
    getMetricBudget(current.hostId, current.id)
  ]);
  if (!responses.isCurrent(expected)) return;
  catalog.value = definitions; registrations.value = mappings; budget.value = quota;
  const preferred = ['cpu_utilization_percent', 'memory_utilization_percent', 'disk_utilization_percent', 'network_receive_bytes_per_second'];
  selection.value = options.value.filter((series) => preferred.some((name) => series.metric === `lisops_host_${name}_v1`)).slice(0, 5).map(seriesKey);
  updates.refresh();
}

/** 查询最多五图，使用与窗口相容的步长，结果只关联发起时的主机及筛选。 */
async function loadMetrics(): Promise<void> {
  const current = agent.value;
  const expected = responses.current();
  const selected = options.value.filter((series) => selection.value.includes(seriesKey(series))).slice(0, 5);
  if (!current || !selected.length) return;
  const to = Date.now();
  const from = to - windowMinutes.value * 60_000;
  const step = windowMinutes.value <= 60 ? 15 : windowMinutes.value <= 1440 ? 60 : 600;
  const result = await queryMetrics(current.hostId, {
    agentId: current.id, series: selected, from: new Date(from).toISOString(), to: new Date(to).toISOString(), stepSeconds: step, aggregation: aggregation.value
  });
  if (responses.isCurrent(expected)) loaded.value = { result, from, to, step };
}

/** 筛选变化使旧图立即失效，避免用新时间标签解释旧查询结果。 */
function applyFilters(): void {
  responses.invalidate();
  loaded.value = null;
  updates.refresh();
}
</script>

<template>
  <section>
    <header class="page-heading"><div><p class="eyebrow">HOST METRICS</p><h1>主机指标</h1><p class="muted">每 15 秒采集，图表每 10 秒刷新。原始数据可查询七天。</p></div><button :disabled="updates.pending.value || setup.pending.value" @click="updates.refresh">刷新图表</button></header>
    <AgentSelector :disabled="setup.pending.value" @select="selectAgent" />
    <OperationFeedback :failure="setup.failure.value" />
    <template v-if="agent">
      <p class="fine-print">主机 {{ agent.hostId }} · 探针 {{ agent.name }} · 连接 {{ agent.status }}</p>
      <p v-if="updates.stale.value" class="stale-notice" role="status">数据陈旧或正在查询，请勿把旧图当作当前状态。</p>
      <div v-if="budget" class="notice">探针系列 {{ budget.perAgentSeries }}/{{ budget.perAgentLimit }} · 主机系列 {{ budget.fleetHostSeries }}/{{ budget.fleetHostLimit }} · 待确认 {{ budget.pendingRows }}/{{ budget.pendingRowsLimit }} · 待确认存储 {{ budget.pendingBytes }} 字节 · 最旧 {{ budget.oldestPendingAgeSeconds }} 秒 <strong v-if="budget.overduePending">存在超期未决项</strong> <strong v-if="budget.newIdentityPaused">新身份接收已背压</strong></div>
      <form class="card filter-row" @submit.prevent="applyFilters">
        <label>时间窗口<select v-model.number="windowMinutes"><option :value="15">最近 15 分钟</option><option :value="60">最近 1 小时</option><option :value="1440">最近 24 小时</option><option :value="10080">最近 7 天</option></select></label>
        <label>聚合<select v-model="aggregation"><option value="AVG">平均值</option><option value="MIN">最小值</option><option value="MAX">最大值</option><option value="LAST">最后观测</option><option value="SUM">逻辑点之和</option><option value="COUNT">逻辑点个数</option><option value="RAW">原始点（最多 2000 点）</option></select></label>
        <label class="series-select">图表系列（最多显示五条）<select v-model="selection" multiple size="5"><option v-for="series in options" :key="seriesKey(series)" :value="seriesKey(series)">{{ metricName(series.metric) }} {{ series.dimensions.mount ?? series.dimensions.device ?? '' }}</option></select></label>
        <button type="submit" :disabled="updates.pending.value || !selection.length">应用筛选</button>
      </form>
      <OperationFeedback :failure="updates.failure.value" />
      <div v-if="loaded" class="metric-grid"><MetricChart v-for="series in loaded.result.series" :key="seriesKey(series.series)" :series="series" :from="loaded.from" :to="loaded.to" :step-seconds="loaded.step" :stale="updates.stale.value" /></div>
      <p class="fine-print">缺失、未确认或不支持的数据不补零。补传、时钟偏差和有限超前会保留质量标记。30 天降采样尚未部署。</p>
      <div class="card"><h2>已登记采集维度</h2><div class="table-scroll"><table><thead><tr><th>维度</th><th>别名</th><th>批准目标</th><th>设备身份</th></tr></thead><tbody><tr v-for="entry in registrations" :key="entry.dimension + entry.alias"><td>{{ entry.dimension }}</td><td>{{ entry.alias }}</td><td>{{ entry.canonicalTarget }}</td><td>{{ entry.deviceIdentity }}</td></tr><tr v-if="!registrations.length"><td colspan="4">尚无磁盘或网络登记，仅基础无维度指标可查询。</td></tr></tbody></table></div></div>
      <MetricRegistrationForm v-if="can('metric:write')" :key="agent.id" :agent="agent" @registered="setup.execute(initialize)" />
    </template>
  </section>
</template>
