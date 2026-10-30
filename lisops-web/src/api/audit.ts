// 审计查询接口：普通分页与导出使用独立端点，保留各自授权和审计语义。
import { queryString, request } from './client';
import type { AuditPage } from '../generated/identity-hosts-api';

export type AuditPageQuery = {
  page: number; size: number; traceId?: string; action?: string; outcome?: string; actorId?: string;
};

/** 查询当前筛选页，不在浏览器拼接跨页结果。 */
export function listAuditEvents(query: AuditPageQuery): Promise<AuditPage> {
  return request('/audit-events' + queryString(query), 'AuditPage');
}

/** 通过专用接口获取当前导出页，响应仍经统一合同验证。 */
export function exportAuditEvents(query: AuditPageQuery): Promise<AuditPage> {
  return request('/audit-events/export' + queryString(query), 'AuditPage');
}
