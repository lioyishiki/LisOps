// 告警接口：集中规则版本、生命周期动作及通知的协议映射。
import { queryString, request } from './client';
import type { AlertDeliveryRetry, AlertEvidence, AlertNotificationPage, AlertPage, AlertRecord, AlertRule, AlertRuleRequest, AlertRules } from '../generated/identity-hosts-api';

/** 查询主机规则，最终资源授权由服务端核对。 */
export function listAlertRules(hostId: string): Promise<AlertRules> {
  return request('/alert-rules' + queryString({ hostId }), 'AlertRules');
}

/** 按主机和生命周期状态分页读取告警。 */
export function listAlerts(query: { hostId: string; status: string; page: number; size: number }): Promise<AlertPage> {
  return request('/alerts' + queryString(query), 'AlertPage');
}

/** 读取当前用户最新通知，通知范围独立于主机筛选。 */
export function listAlertNotifications(size: number): Promise<AlertNotificationPage> {
  return request('/notifications' + queryString({ size }), 'AlertNotificationPage');
}

/** 读取告警当前记录。 */
export function getAlert(alertId: string): Promise<AlertRecord> {
  return request(`/alerts/${encodeURIComponent(alertId)}`, 'AlertRecord');
}

/** 读取触发时冻结的规则及证据查询上下文。 */
export function getAlertEvidence(alertId: string): Promise<AlertEvidence> {
  return request(`/alerts/${encodeURIComponent(alertId)}/evidence`, 'AlertEvidence');
}

/** 人工确认告警，由服务端记录操作者。 */
export function acknowledgeAlert(alertId: string): Promise<AlertRecord> {
  return request(`/alerts/${encodeURIComponent(alertId)}/acknowledge`, 'AlertRecord', { method: 'POST' });
}

/** 恢复告警通知投递，不在前端重建事件。 */
export function retryAlertDelivery(alertId: string): Promise<AlertDeliveryRetry> {
  return request(`/alerts/${encodeURIComponent(alertId)}/delivery-retry`, 'AlertDeliveryRetry', { method: 'POST' });
}

/** 新建规则，绑定已登记系列和明确的迟滞阈值。 */
export function createAlertRule(rule: AlertRuleRequest): Promise<AlertRule> {
  return request('/alert-rules', 'AlertRule', { method: 'POST', body: rule });
}

/** 携带配置版本更新规则，冲突保留为统一业务错误。 */
export function updateAlertRule(ruleId: string, rule: AlertRuleRequest): Promise<AlertRule> {
  return request(`/alert-rules/${encodeURIComponent(ruleId)}`, 'AlertRule', { method: 'PUT', body: rule });
}

/** 按当前版本删除规则，历史引用仍由服务端保存。 */
export function deleteAlertRule(ruleId: string, version: number): Promise<null> {
  return request(`/alert-rules/${encodeURIComponent(ruleId)}` + queryString({ version }), 'NullResult', { method: 'DELETE' });
}
