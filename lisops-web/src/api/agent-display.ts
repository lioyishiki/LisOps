export const agentStatusLabels = { ONLINE: '在线', OFFLINE: '离线', REVOKED: '已吊销' };
const reasonLabels: Record<string, string> = {
  NONE: '—',
  NEVER_CONNECTED: '等待有效心跳',
  CONNECTION_REPLACED: '已被新连接替换',
  CONNECTION_CLOSED: '连接已关闭',
  HEARTBEAT_TIMEOUT: '有效心跳已超时',
  ROUTE_LOST: '连接路由失效',
  CREDENTIAL_ROTATED: '身份已轮换，等待新身份连接',
  CREDENTIAL_REVOKED: '身份已吊销',
  RECOVERY_ISOLATED: '业务恢复隔离中'
};

export function disconnectLabel(reason: string | null): string {
  return reason ? reasonLabels[reason] ?? '连接不可用' : '—';
}

export function receiveTime(timestamp: string | null): string {
  return timestamp ? new Date(timestamp).toLocaleString() : '尚未收到';
}
