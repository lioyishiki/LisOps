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

function saveAuditPage(page: AuditPage): void {
  const file = new Blob([JSON.stringify(page, null, 2) + '\n'], { type: 'application/json' });
  const url = URL.createObjectURL(file);
  const link = document.createElement('a');
  link.href = url;
  link.download = 'lisops-audit-events.json';
  try {
    document.body.append(link);
    link.click();
  } finally {
    link.remove();
    URL.revokeObjectURL(url);
  }
}

export async function downloadAuditPage(query: AuditExportQuery): Promise<void> {
  const page = await request('/audit-events/export' + queryString(query), 'AuditPage');
  saveAuditPage(page);
}
