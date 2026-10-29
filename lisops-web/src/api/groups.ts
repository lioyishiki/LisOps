// 主机分组接口：维护单层组织关系，并按服务端授权分页读取成员。
import { queryString, request } from './client';
import type { CreateHostGroup, HostGroup, HostGroups, HostPage, UpdateHostGroup } from '../generated/identity-hosts-api';

/** 读取可访问分组，供列表和资产编辑共用。 */
export function listHostGroups(): Promise<HostGroups> {
  return request('/host-groups', 'HostGroups');
}

/** 新建分组，成员迁移使用主机资产接口。 */
export function createHostGroup(group: CreateHostGroup): Promise<HostGroup> {
  return request('/host-groups', 'HostGroup', { method: 'POST', body: group });
}

/** 以当前版本更新分组名称。 */
export function updateHostGroup(groupId: string, group: UpdateHostGroup): Promise<HostGroup> {
  return request(`/host-groups/${encodeURIComponent(groupId)}`, 'HostGroup', { method: 'PUT', body: group });
}

/** 删除指定版本的空分组，非空约束由服务端执行。 */
export function deleteHostGroup(groupId: string, version: number): Promise<null> {
  return request(`/host-groups/${encodeURIComponent(groupId)}` + queryString({ version }), 'NullResult', { method: 'DELETE' });
}

/** 查询组内当前账户可见成员，不扩大资源授权。 */
export function listGroupMembers(groupId: string, query: { page: number; size: number }): Promise<HostPage> {
  return request(`/host-groups/${encodeURIComponent(groupId)}/members` + queryString(query), 'HostPage');
}
