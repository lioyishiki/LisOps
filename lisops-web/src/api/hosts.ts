// 主机资产接口：集中列表条件、版本锁和批量分组的协议映射。
import { queryString, request } from './client';
import type { BatchHostGroup, CreateHost, Host, HostPage, UpdateHost } from '../generated/identity-hosts-api';

export type HostPageQuery = {
  page: number; size: number; name?: string; groupId?: string; status?: string; sort?: string; order?: string;
};

/** 查询授权范围内资产，空筛选项沿用统一查询编码规则。 */
export function listHosts(query: HostPageQuery): Promise<HostPage> {
  return request('/hosts' + queryString(query), 'HostPage');
}

/** 创建资产记录，探针注册由独立流程完成。 */
export function createHost(host: CreateHost): Promise<Host> {
  return request('/hosts', 'Host', { method: 'POST', body: host });
}

/** 携带当前版本更新资产，冲突由统一请求边界交给页面处理。 */
export function updateHost(hostId: string, host: UpdateHost): Promise<Host> {
  return request(`/hosts/${encodeURIComponent(hostId)}`, 'Host', { method: 'PUT', body: host });
}

/** 删除指定版本资产，避免覆盖并发修改。 */
export function deleteHost(hostId: string, version: number): Promise<null> {
  return request(`/hosts/${encodeURIComponent(hostId)}` + queryString({ version }), 'NullResult', { method: 'DELETE' });
}

/** 一次提交所选资产版本与目标分组，授权范围不随分组变化。 */
export function moveHostsToGroup(selection: BatchHostGroup): Promise<null> {
  return request('/hosts/batch-group', 'NullResult', { method: 'POST', body: selection });
}
