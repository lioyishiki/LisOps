// 定时巡检领域接口：精确配置、批准与触发事实共享生成合同和统一传输边界。
import { queryString, request } from './client';
import type { ScheduleApproval, ScheduleApprovalRequest, ScheduleApprovals, ScheduleEnable, SchedulePlan, SchedulePlans, SchedulePlanWrite, SchedulePreview, SchedulePreviewRequest, ScheduleRunPage } from '../generated/identity-hosts-api';

/** 读取当前主机资源范围完整覆盖的计划。 */
export function listSchedulePlans(): Promise<SchedulePlans> {
  return request('/schedules', 'SchedulePlans');
}
/** 读取最新版本，避免用列表中的陈旧摘要批准内容。 */
export function getSchedulePlan(id: string): Promise<SchedulePlan> {
  return request(`/schedules/${encodeURIComponent(id)}`, 'SchedulePlan');
}
/** 新建默认停用计划；启用必须经过独立审批。 */
export function createSchedulePlan(body: SchedulePlanWrite): Promise<SchedulePlan> {
  return request('/schedules', 'SchedulePlan', { method: 'POST', body });
}
/** CAS修改将撤销旧批准并失效旧租约。 */
export function updateSchedulePlan(id: string, body: SchedulePlanWrite): Promise<SchedulePlan> {
  return request(`/schedules/${encodeURIComponent(id)}`, 'SchedulePlan', { method: 'PUT', body });
}
/** 使用明确目标状态启停，避免重复请求意外反转。 */
export function enableSchedulePlan(id: string, body: ScheduleEnable): Promise<SchedulePlan> {
  return request(`/schedules/${encodeURIComponent(id)}/enabled`, 'SchedulePlan', { method: 'PUT', body });
}
/** 软删除保留历史和已经开始的任务。 */
export function deleteSchedulePlan(id: string, version: number): Promise<null> {
  return request(`/schedules/${encodeURIComponent(id)}` + queryString({ version }), 'NullResult', { method: 'DELETE' });
}
/** 只读预览下五个UTC和带offset本地时间，不创建任务。 */
export function previewSchedule(body: SchedulePreviewRequest): Promise<SchedulePreview> {
  return request('/schedules/preview', 'SchedulePreview', { method: 'POST', body });
}
/** 批准最长二十四小时精确许可，不能在审批时替换计划内容。 */
export function approveSchedulePlan(id: string, body: ScheduleApprovalRequest): Promise<ScheduleApproval> {
  return request(`/schedules/${encodeURIComponent(id)}/approvals`, 'ScheduleApproval', { method: 'POST', body });
}
/** 查询审批消耗或撤销状态，旧版本不能借用。 */
export function listScheduleApprovals(id: string): Promise<ScheduleApprovals> {
  return request(`/schedules/${encodeURIComponent(id)}/approvals`, 'ScheduleApprovals');
}
/** 触发历史保留跳过和拒绝，只有真实任务来源才有taskId。 */
export function listScheduledRuns(id: string, parameters: { page: number; size: number }): Promise<ScheduleRunPage> {
  return request(`/schedules/${encodeURIComponent(id)}/runs` + queryString(parameters), 'ScheduleRunPage');
}
