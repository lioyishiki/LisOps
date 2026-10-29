// 只读诊断接口：经服务端授权与归档访问证据，不暴露对象存储直链。
import { request } from './client';
import type { DiagnosticQuery, DiagnosticQueryResult, EvidenceDocument, EvidenceMetadata } from '../generated/identity-hosts-api';

/** 提交有限诊断参数，采集权限及归档规则由服务端负责。 */
export function collectDiagnosticEvidence(hostId: string, query: DiagnosticQuery): Promise<DiagnosticQueryResult> {
  return request(`/hosts/${encodeURIComponent(hostId)}/diagnostic-query`, 'DiagnosticQueryResult', { method: 'POST', body: query });
}

/** 按用户提供的引用读取元数据，标识只作为单个路径段。 */
export function getEvidenceMetadata(evidenceId: string): Promise<EvidenceMetadata> {
  return request(`/evidence/${encodeURIComponent(evidenceId)}`, 'EvidenceMetadata');
}

/** 每次内容读取重新经服务端授权，不复用临时存储地址。 */
export function getEvidenceContent(evidenceId: string): Promise<EvidenceDocument> {
  return request(`/evidence/${encodeURIComponent(evidenceId)}/content`, 'EvidenceDocument');
}
