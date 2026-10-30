// 探针管理接口：身份变更和连接读取共用合同，秘密展示由组件生命周期约束。
import { queryString, request } from './client';
import type { Agent, AgentIdentity, AgentPage, AgentProbe, RenameAgent } from '../generated/identity-hosts-api';

export type AgentPageQuery = { page: number; size: number; status?: string; sort?: string; order?: string };

/** 查询授权范围内探针，不在浏览器推算在线状态。 */
export function listAgents(query: AgentPageQuery): Promise<AgentPage> {
  return request('/agents' + queryString(query), 'AgentPage');
}

/** 读取服务端确认的单个探针状态。 */
export function getAgent(agentId: string): Promise<Agent> {
  return request(`/agents/${encodeURIComponent(agentId)}`, 'Agent');
}

/** 改名后使用返回记录更新页面，避免客户端拼造状态。 */
export function renameAgent(agentId: string, change: RenameAgent): Promise<Agent> {
  return request(`/agents/${encodeURIComponent(agentId)}`, 'Agent', { method: 'PATCH', body: change });
}

/** 轮换身份并仅返回本次签发的秘密。 */
export function rotateAgentIdentity(agentId: string): Promise<AgentIdentity> {
  return request(`/agents/${encodeURIComponent(agentId)}/credentials/rotate`, 'AgentIdentity', { method: 'POST' });
}

/** 吊销身份后返回服务端的新连接状态。 */
export function revokeAgentIdentity(agentId: string): Promise<Agent> {
  return request(`/agents/${encodeURIComponent(agentId)}/revoke`, 'Agent', { method: 'POST' });
}

/** 发起受控只读探测，不提供任意远程命令。 */
export function probeAgent(agentId: string): Promise<AgentProbe> {
  return request(`/agents/${encodeURIComponent(agentId)}/probe`, 'AgentProbe', { method: 'POST' });
}
