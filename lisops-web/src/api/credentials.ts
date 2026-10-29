// 注册凭证接口：列表只读元数据，原文仅由一次性签发响应返回。
import { queryString, request } from './client';
import type { CredentialMetadata, CredentialPage, IssuedCredential } from '../generated/identity-hosts-api';

/** 元数据分页与秘密签发使用独立合同，避免列表泄露原文。 */
export function listHostCredentials(hostId: string, query: { page: number; size: number }): Promise<CredentialPage> {
  return request(`/hosts/${encodeURIComponent(hostId)}/registration-credentials` + queryString(query), 'CredentialPage');
}

/** 签发一次性原文，调用方必须约束可见性与关闭后的异步回填。 */
export function issueHostCredential(hostId: string): Promise<IssuedCredential> {
  return request(`/hosts/${encodeURIComponent(hostId)}/registration-credentials`, 'IssuedCredential', { method: 'POST', body: {} });
}

/** 撤销凭证后只返回元数据，不恢复已展示过的原文。 */
export function revokeHostCredential(hostId: string, credentialId: string): Promise<CredentialMetadata> {
  return request(`/hosts/${encodeURIComponent(hostId)}/registration-credentials/${encodeURIComponent(credentialId)}`, 'CredentialMetadata', { method: 'DELETE' });
}
