<script setup lang="ts">
// 指标曲线按真实采样时间绘制；缺口断开，不将缺少观测填成零。
import { computed, ref } from 'vue';
import { metricName, metricValue, qualityLabel } from '../api/metric-display';
import type { MetricChartPoint, MetricSeriesResult } from '../generated/identity-hosts-api';

const props = defineProps<{ series: MetricSeriesResult; from: number; to: number; stepSeconds: number; stale: boolean }>();
const selected = ref<MetricChartPoint | null>(null);
const showPoints = ref(false);
const bounds = computed(() => {
  const values = props.series.points.map((point) => point.value);
  const lower = values.length ? Math.min(...values) : 0;
  const upper = values.length ? Math.max(...values) : 1;
  return { lower, range: Math.max(upper - lower, Math.abs(upper) * 0.05, 0.01) };
});
const segments = computed(() => {
  const paths: string[][] = [];
  let previous: MetricChartPoint | null = null;
  for (const point of props.series.points) {
    if (!previous || point.collectedAt - previous.collectedAt > props.stepSeconds * 2000) paths.push([]);
    paths[paths.length - 1]!.push(`${x(point)},${y(point)}`);
    previous = point;
  }
  return paths.map((points) => points.join(' '));
});

/** 将真实毫秒映射到固定图表窗口，避免用数组索引掩盖采样缺口。 */
function x(point: MetricChartPoint): number { return 45 + (point.collectedAt - props.from) / Math.max(1, props.to - props.from) * 700; }
/** 将当前系列数值映射到可见纵轴，保留真实零值与缺失的区别。 */
function y(point: MetricChartPoint): number { return 175 - (point.value - bounds.value.lower) / bounds.value.range * 140; }
/** 按指针所在真实时间选择最近观测，供用户检查时间、单位和质量。 */
function inspect(event: PointerEvent): void {
  const rectangle = event.currentTarget instanceof Element ? event.currentTarget.getBoundingClientRect() : null;
  if (!rectangle) return;
  const instant = props.from + ((event.clientX - rectangle.left) / rectangle.width * 780 - 45) / 700 * (props.to - props.from);
  selected.value = props.series.points.reduce<MetricChartPoint | null>((closest, point) => !closest || Math.abs(point.collectedAt - instant) < Math.abs(closest.collectedAt - instant) ? point : closest, null);
}
</script>

<template>
  <article class="card metric-chart">
    <header class="panel-heading">
      <div><h2>{{ metricName(series.series.metric) }} <small>{{ series.series.dimensions.mount ?? series.series.dimensions.device ?? '' }}</small></h2><span class="fine-print">{{ series.unit }} · {{ series.points.length }} 个展示点</span></div>
      <strong>{{ stale ? '数据陈旧' : series.latest ? metricValue(series.latest.value, series.unit) : '暂无有效实时值' }}</strong>
    </header>
    <p v-if="series.unconfirmedPoints" class="stale-notice">{{ series.unconfirmedPoints }} 个原始点尚未确认，未计入有效曲线。</p>
    <p v-if="series.missingReasons.length" class="stale-notice">采集质量：{{ series.missingReasons.map(qualityLabel).join('、') }}</p>
    <svg v-if="series.points.length" viewBox="0 0 780 220" role="img" :aria-label="metricName(series.series.metric) + ' 随时间变化曲线'" @pointermove="inspect" @pointerleave="selected = null">
      <title>缺口断开显示，悬停可查看真实时间和质量标记。</title>
      <line x1="45" y1="185" x2="745" y2="185" class="chart-axis" />
      <line x1="45" y1="20" x2="45" y2="185" class="chart-axis" />
      <polyline v-for="(segment, index) in segments" :key="index" :points="segment" class="chart-line" />
      <circle v-if="selected" :cx="x(selected)" :cy="y(selected)" r="4" class="chart-point" />
      <text x="45" y="210">{{ new Date(from).toLocaleTimeString() }}</text>
      <text x="745" y="210" text-anchor="end">{{ new Date(to).toLocaleTimeString() }}</text>
      <text x="50" y="20">{{ metricValue(bounds.lower + bounds.range, series.unit) }}</text>
    </svg>
    <p v-else class="empty-state">此窗口没有已确认观测。请检查采集能力、维度登记和数据源状态。</p>
    <p v-if="selected" role="status">{{ new Date(selected.collectedAt).toLocaleString() }} · {{ metricValue(selected.value, series.unit) }} · {{ selected.logicalPoints }} 个逻辑点 · {{ selected.quality.map(qualityLabel).join('、') || '质量正常' }}</p>
    <p v-else class="fine-print">最近有效实时采样：{{ series.latest ? new Date(series.latest.collectedAt).toLocaleString() : '无' }}。补传和异常时间点可查，不推进实时值。</p>
    <button type="button" class="text-link" @click="showPoints = !showPoints">{{ showPoints ? '收起数据表' : '查看数据表与质量' }}</button>
    <div v-if="showPoints" class="table-scroll"><table><thead><tr><th>采样时间</th><th>数值</th><th>逻辑点</th><th>质量</th></tr></thead><tbody><tr v-for="point in series.points" :key="point.collectedAt"><td>{{ new Date(point.collectedAt).toLocaleString() }}</td><td>{{ metricValue(point.value, series.unit) }}</td><td>{{ point.logicalPoints }}</td><td>{{ point.quality.map(qualityLabel).join('、') || '正常' }}</td></tr></tbody></table></div>
  </article>
</template>
