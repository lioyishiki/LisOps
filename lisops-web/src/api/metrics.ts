// 指标接口：统一目录、登记映射和受控查询，展示质量规则保留在显示模块。
import { queryString, request } from './client';
import type { MetricBudget, MetricCatalog, MetricQuery, MetricQueryResult, MetricRegisterRequest, MetricRegistration, MetricRegistrations } from '../generated/identity-hosts-api';

/** 读取服务端指标目录，页面不自行定义可查询指标。 */
export function getMetricCatalog(): Promise<MetricCatalog> {
  return request('/metrics/catalog', 'MetricCatalog');
}

/** 读取指定探针的批准维度映射。 */
export function listMetricRegistrations(hostId: string, agentId: string): Promise<MetricRegistrations> {
  return request(`/hosts/${encodeURIComponent(hostId)}/metrics/registrations` + queryString({ agentId }), 'MetricRegistrations');
}

/** 并行读取页面共用的系列来源，保持目录和登记的请求顺序与失败语义。 */
export async function getMetricSeriesSources(
  hostId: string,
  agentId: string
): Promise<{ catalog: MetricCatalog; registrations: MetricRegistrations }> {
  const [catalog, registrations] = await Promise.all([
    getMetricCatalog(),
    listMetricRegistrations(hostId, agentId)
  ]);
  return { catalog, registrations };
}

/** 查询当前探针预算，避免页面假设固定采集容量。 */
export function getMetricBudget(hostId: string, agentId: string): Promise<MetricBudget> {
  return request(`/hosts/${encodeURIComponent(hostId)}/metrics/budget` + queryString({ agentId }), 'MetricBudget');
}

/** 登记用户明确批准的维度，幂等与不可变约束由服务端执行。 */
export function registerMetricDimension(hostId: string, registration: MetricRegisterRequest): Promise<MetricRegistration> {
  return request(`/hosts/${encodeURIComponent(hostId)}/metrics/registrations`, 'MetricRegistration', { method: 'POST', body: registration });
}

/** 发送有限窗口和明确系列的查询，不接受任意表达式。 */
export function queryMetrics(hostId: string, query: MetricQuery): Promise<MetricQueryResult> {
  return request(`/hosts/${encodeURIComponent(hostId)}/metrics/query`, 'MetricQueryResult', { method: 'POST', body: query });
}
