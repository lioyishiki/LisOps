// 审计导出入口：通过专用导出接口下载当前查询页，并释放浏览器临时资源。
import { queryString, request } from './client';
import type { AuditPage } from '../generated/identity-hosts-api';

type AuditExportQuery = {
  page: number;
  size: number;
  traceId?: string;
  action?: string;
  outcome?: string;
  actorId?: string;
};

/** 把已授权查询页保存为 JSON 文件，并在点击后回收下载节点和对象 URL。 */
function saveAuditPage(page: AuditPage): void {
  const file = new Blob([JSON.stringify(page, null, 2) + '\n'], { type: 'application/json' });
  const url = URL.createObjectURL(file);
  const link = document.createElement('a');
  link.href = url;
  link.download = 'lisops-audit-events.json';
  try {
    document.body.append(link);
    link.click();
  // 对象 URL 持有 Blob 内存；下载触发后无论结果如何都要释放。
  } finally {
    link.remove();
    URL.revokeObjectURL(url);
  }
}

/** 调用有独立授权与审计语义的导出接口，再触发浏览器文件下载。 */
export async function downloadAuditPage(query: AuditExportQuery): Promise<void> {
  const page = await request('/audit-events/export' + queryString(query), 'AuditPage');
  saveAuditPage(page);
}
