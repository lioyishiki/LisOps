// 主机授权接口：资源范围授权与身份的动作权限保持独立。
import { request } from './client';
import type { CreateHostGrant, HostGrant, HostGrants } from '../generated/identity-hosts-api';

/** 读取目标主机的显式授权主体。 */
export function listHostGrants(hostId: string): Promise<HostGrants> {
  return request(`/hosts/${encodeURIComponent(hostId)}/grants`, 'HostGrants');
}

/** 提交明确选择的用户或角色主体，最终合法性由服务端校验。 */
export function createHostGrant(hostId: string, grant: CreateHostGrant): Promise<HostGrant> {
  return request(`/hosts/${encodeURIComponent(hostId)}/grants`, 'HostGrant', { method: 'POST', body: grant });
}

/** 撤销一项显式范围授权。 */
export function deleteHostGrant(hostId: string, grantId: string): Promise<null> {
  return request(`/hosts/${encodeURIComponent(hostId)}/grants/${encodeURIComponent(grantId)}`, 'NullResult', { method: 'DELETE' });
}
