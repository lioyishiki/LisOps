<script setup lang="ts">
// 指标曲线按真实采样时间绘制；缺口断开，不将缺少观测填成零。
import { computed, ref } from 'vue';
import { use } from 'echarts/core';
import { CanvasRenderer } from 'echarts/renderers';
import { LineChart } from 'echarts/charts';
import { AriaComponent, GridComponent, TooltipComponent } from 'echarts/components';
import VChart from 'vue-echarts';
import { metricChartOption, type MetricChartDatum } from '../charts/metric-option';
import { metricName, metricValue, qualityLabel } from '../api/metric-display';
import type { MetricChartPoint, MetricSeriesResult } from '../generated/identity-hosts-api';

use([CanvasRenderer, LineChart, AriaComponent, GridComponent, TooltipComponent]);

const props = defineProps<{
  series: MetricSeriesResult;
  from: number;
  to: number;
  stepSeconds: number;
  stale: boolean;
}>();
const selected = ref<MetricChartPoint | null>(null);
const showPoints = ref(false);
const option = computed(() => metricChartOption(props));

/** ECharts 返回当前命中数据，质量详情使用同一原始观测，不另建指针定位算法。 */
function inspect(event: { data?: unknown }): void {
  selected.value = (event.data as MetricChartDatum | undefined)?.observation ?? null;
}
</script>

<template>
  <article class="card metric-chart">
    <header class="panel-heading">
      <div>
        <h2>
          {{ metricName(series.series.metric) }}
          <small>{{
            series.series.dimensions.mount ?? series.series.dimensions.device ?? ''
          }}</small>
        </h2>
        <span class="fine-print">{{ series.unit }} · {{ series.points.length }} 个展示点</span>
      </div>
      <strong>{{
        stale
          ? '数据陈旧'
          : series.latest
            ? metricValue(series.latest.value, series.unit)
            : '暂无有效实时值'
      }}</strong>
    </header>
    <p v-if="series.unconfirmedPoints" class="stale-notice">
      {{ series.unconfirmedPoints }} 个原始点尚未确认，未计入有效曲线。
    </p>
    <p v-if="series.missingReasons.length" class="stale-notice">
      采集质量：{{ series.missingReasons.map(qualityLabel).join('、') }}
    </p>
    <VChart
      v-if="series.points.length"
      class="metric-canvas"
      :option="option"
      autoresize
      @mouseover="inspect"
      @globalout="selected = null"
    />
    <p v-else class="empty-state">此窗口没有已确认观测。请检查采集能力、维度登记和数据源状态。</p>
    <p v-if="selected" role="status">
      {{ new Date(selected.collectedAt).toLocaleString() }} ·
      {{ metricValue(selected.value, series.unit) }} · {{ selected.logicalPoints }} 个逻辑点 ·
      {{ selected.quality.map(qualityLabel).join('、') || '质量正常' }}
    </p>
    <p v-else class="fine-print">
      最近有效实时采样：{{
        series.latest ? new Date(series.latest.collectedAt).toLocaleString() : '无'
      }}。补传和异常时间点可查，不推进实时值。
    </p>
    <el-button link native-type="button" class="text-link" @click="showPoints = !showPoints">{{
      showPoints ? '收起数据表' : '查看数据表与质量'
    }}</el-button>
    <div v-if="showPoints" class="table-scroll">
      <el-table :data="series.points">
        <!-- @vue-generic {MetricChartPoint} -->
        <el-table-column label="采样时间"
          ><template #default="{ row: point }">{{
            new Date(point.collectedAt).toLocaleString()
          }}</template></el-table-column
        >
        <!-- @vue-generic {MetricChartPoint} -->
        <el-table-column label="数值"
          ><template #default="{ row: point }">{{
            metricValue(point.value, series.unit)
          }}</template></el-table-column
        >
        <!-- @vue-generic {MetricChartPoint} -->
        <el-table-column label="逻辑点"
          ><template #default="{ row: point }">{{ point.logicalPoints }}</template></el-table-column
        >
        <!-- @vue-generic {MetricChartPoint} -->
        <el-table-column label="质量"
          ><template #default="{ row: point }">{{
            point.quality.map(qualityLabel).join('、') || '正常'
          }}</template></el-table-column
        >
      </el-table>
    </div>
  </article>
</template>
