// 指标展示只转换固定目录语义，不执行或拼接任意时序表达式。
import type { MetricDefinition, MetricRegistration, MetricSeries } from '../generated/identity-hosts-api';

const names: Record<string, string> = {
  cpu_utilization_percent: 'CPU 使用率', cpu_load1: '1 分钟负载', cpu_load5: '5 分钟负载', cpu_load15: '15 分钟负载', cpu_logical_cores: '逻辑核心数',
  memory_total_bytes: '总内存', memory_used_bytes: '已用内存', memory_available_bytes: '可用内存', memory_utilization_percent: '内存使用率', memory_swap_used_bytes: '已用交换空间',
  disk_total_bytes: '磁盘总容量', disk_used_bytes: '磁盘已用容量', disk_available_bytes: '磁盘可用容量', disk_utilization_percent: '磁盘使用率', disk_inode_utilization_percent: 'inode 使用率',
  network_receive_bytes_total: '累计接收字节', network_transmit_bytes_total: '累计发送字节', network_receive_errors_total: '累计接收错误', network_transmit_errors_total: '累计发送错误',
  network_receive_bytes_per_second: '接收速率', network_transmit_bytes_per_second: '发送速率', uptime_seconds: '运行时间'
};
const qualityNames: Record<string, string> = {
  GOOD: '正常', BACKFILL: '断网补传', CLOCK_SKEW: '时钟偏差', CLOCK_AHEAD: '采样时刻超前',
  UNSUPPORTED: '当前平台不支持', INSUFFICIENT_SAMPLE: '有效样本不足', COUNTER_RESET: '累计计数已重置',
  COLLECTION_TIMEOUT: '采集超时', PERMISSION_DENIED: '采集权限不足', MAPPING_CHANGED: '采集映射已变化',
  COLLECTOR_BUSY: '上一轮采集尚未结束', COLLECTOR_TIMEOUT: '采集器超时', COLLECTOR_PANIC: '采集器异常',
  COLLECTOR_UNAVAILABLE: '采集接口不可用', DISK_FILESYSTEM_REJECTED: '文件系统不在允许范围', NETWORK_IDENTITY_UNAVAILABLE: '网络接口身份无法确认',
  UNAVAILABLE: '来源不可用', SOURCE_GAP: '存在未确认或缺失原始点'
};

/** 将固定质量和缺失原因转换成用户可读说明，未知固定码原样显示。 */
export function qualityLabel(reason: string): string { return qualityNames[reason] ?? reason; }

/** 将固定版本化名称转换成中文，并保留未知名称供后续兼容显示。 */
export function metricName(metric: string): string {
  return names[metric.replace(/^lisops_host_/, '').replace(/_v1$/, '')] ?? metric;
}

/** 基于平台已登记别名构造合法系列，未登记的磁盘和网络不会自动出现。 */
export function metricOptions(catalog: MetricDefinition[], registrations: MetricRegistration[]): MetricSeries[] {
  return catalog.flatMap((definition) => {
    if (!definition.dimensions.length) return [{ metric: definition.name, dimensions: {} }];
    const dimension = definition.dimensions[0];
    return registrations.filter((entry) => entry.dimension === dimension).map((entry) => ({
      metric: definition.name,
      dimensions: dimension === 'mount' ? { mount: entry.alias } : { device: entry.alias }
    }));
  });
}

/** 生成稳定的页面选择键，维度只能来自受控合同。 */
export function seriesKey(series: MetricSeries): string {
  return `${series.metric}:${series.dimensions.mount ?? series.dimensions.device ?? ''}`;
}

/** 按单位格式化真实观测，调用方须对缺失值单独展示。 */
export function metricValue(observed: number, unit: string): string {
  if (unit === 'percent') return `${observed.toFixed(2)}%`;
  if (unit === 'bytes' || unit === 'bytes_per_second') {
    const scale = observed >= 1024 ** 3 ? 3 : observed >= 1024 ** 2 ? 2 : observed >= 1024 ? 1 : 0;
    return `${(observed / 1024 ** scale).toFixed(2)} ${['B', 'KiB', 'MiB', 'GiB'][scale]}${unit.endsWith('second') ? '/s' : ''}`;
  }
  return `${observed.toFixed(2)}${unit === 'seconds' ? ' 秒' : ''}`;
}
