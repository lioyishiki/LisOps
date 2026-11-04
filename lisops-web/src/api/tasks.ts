// 受控任务领域接口：传输、会话、CSRF和完整合同校验继续由统一client负责。
import { queryString, request } from './client';
import type { TaskApproval, TaskCancel, TaskCommandCatalog, TaskCreate, TaskEvents, TaskOutputChunks, TaskPage, TaskRecord, TaskRetry, TaskReview } from '../generated/identity-hosts-api';

/** 读取服务端固定目录，浏览器不能选择任意可执行路径。 */
export function listTaskCommands(): Promise<TaskCommandCatalog> {
  return request('/tasks/catalog', 'TaskCommandCatalog');
}
/** 分页读取授权主机上的任务。 */
export function listTasks(parameters: { hostId?: string; page: number; size: number }): Promise<TaskPage> {
  return request('/tasks' + queryString(parameters), 'TaskPage');
}
/** 提交待独立审批的明确意图，幂等键由调用方保留至响应确定。 */
export function createTask(body: TaskCreate): Promise<TaskRecord> {
  return request('/tasks', 'TaskRecord', { method: 'POST', body });
}
/** 读取当前状态，MQ确认不能替代实际执行与最终结果。 */
export function getTask(id: string): Promise<TaskRecord> {
  return request(`/tasks/${encodeURIComponent(id)}`, 'TaskRecord');
}
/** 批准当前版本，不能通过审批请求替换命令。 */
export function approveTask(id: string, body: TaskApproval): Promise<TaskRecord> {
  return request(`/tasks/${encodeURIComponent(id)}/approve`, 'TaskRecord', { method: 'POST', body });
}
/** 拒绝未开始任务，独立事件与取消终态由服务端裁决。 */
export function rejectTask(id: string, body: TaskApproval): Promise<TaskRecord> {
  return request(`/tasks/${encodeURIComponent(id)}/reject`, 'TaskRecord', { method: 'POST', body });
}
/** 请求取消，页面不能在收到请求响应时自行认定进程已经终止。 */
export function cancelTask(id: string, body: TaskCancel): Promise<TaskRecord> {
  return request(`/tasks/${encodeURIComponent(id)}/cancel`, 'TaskRecord', { method: 'POST', body });
}
/** 记录复核结论，接口不隐式重执行。 */
export function reviewTask(id: string, body: TaskReview): Promise<TaskRecord> {
  return request(`/tasks/${encodeURIComponent(id)}/review`, 'TaskRecord', { method: 'POST', body });
}
/** 拓扑修复后恢复原消息的有限投递周期，不创建另一项执行意图。 */
export function retryTaskDelivery(id: string, body: TaskApproval): Promise<TaskRecord> {
  return request(`/tasks/${encodeURIComponent(id)}/delivery/retry`, 'TaskRecord', { method: 'POST', body });
}
/** 已可信终止的安全任务可显式申请新任务，不能复用旧审批。 */
export function retryTask(id: string, body: TaskRetry): Promise<TaskRecord> {
  return request(`/tasks/${encodeURIComponent(id)}/retry`, 'TaskRecord', { method: 'POST', body });
}
/** 读取追加式事实，分开展示入队、派发、启动与完成。 */
export function getTaskEvents(id: string): Promise<TaskEvents> {
  return request(`/tasks/${encodeURIComponent(id)}/events`, 'TaskEvents');
}
/** 排他游标读取已脱敏输出，浏览器不请求无界响应。 */
export function getTaskOutput(id: string, afterSequence = -1): Promise<TaskOutputChunks> {
  return request(`/tasks/${encodeURIComponent(id)}/output` + queryString({ afterSequence }), 'TaskOutputChunks');
}
