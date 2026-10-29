// 图表业务适配：只解释采样缺口和质量，坐标、命中检测、缩放及提示交给 ECharts。
import type { EChartsOption } from 'echarts';
import { metricName, metricValue } from '../api/metric-display';
import type { MetricChartPoint, MetricSeriesResult } from '../generated/identity-hosts-api';

export type MetricChartDatum = { value: [number, number | null]; observation?: MetricChartPoint };
type MetricChartWindow = {
  series: MetricSeriesResult;
  from: number;
  to: number;
  stepSeconds: number;
};

/** 空、单点、连续和恰好双步长保持原值；超过双步长插入 null，禁止补零或连线。 */
export function metricChartData(
  points: MetricChartPoint[],
  stepSeconds: number
): MetricChartDatum[] {
  return points.flatMap((point, index) => {
    const previous = points[index - 1];
    const gap: MetricChartDatum[] =
      previous && point.collectedAt - previous.collectedAt > stepSeconds * 2000
        ? [{ value: [previous.collectedAt + 1, null] }]
        : [];
    return [...gap, { value: [point.collectedAt, point.value], observation: point }];
  });
}

/** 使用真实时间轴和明确窗口，提示以富文本渲染，服务端标签不会进入 HTML。 */
export function metricChartOption(window: MetricChartWindow): EChartsOption {
  const name = metricName(window.series.series.metric);
  return {
    animation: false,
    color: ['#25674d'],
    aria: {
      enabled: true,
      description: `${name} 随真实采样时间变化，超过两个采样步长的缺口断开显示。`
    },
    grid: { left: 65, right: 24, top: 24, bottom: 44 },
    xAxis: { type: 'time', min: window.from, max: window.to },
    yAxis: { type: 'value', scale: true, name: window.series.unit },
    tooltip: {
      trigger: 'axis',
      renderMode: 'richText',
      valueFormatter: (observed) =>
        typeof observed === 'number' ? metricValue(observed, window.series.unit) : '无观测'
    },
    series: [
      {
        name,
        type: 'line',
        connectNulls: false,
        showSymbol: true,
        symbolSize: 5,
        data: metricChartData(window.series.points, window.stepSeconds)
      }
    ]
  };
}
