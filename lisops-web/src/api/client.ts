import { identitySchemas, type IdentitySchemas } from '../generated/identity-hosts-api';
import { matchesSchema } from './schema';

let csrfToken = '';
let expireSession = () => {};

const errorMessages: Record<number, string> = {
  400: '输入不符合要求，请检查后重试。',
  401: '登录已失效，请重新登录。',
  403: '权限不足，或请求安全校验未通过。',
  404: '资源不存在，或当前账户不可访问。',
  409: '数据已变更或存在冲突。已保留输入，请刷新列表后核对。',
  429: '操作过于频繁或账户暂时锁定，请稍后重试。',
  503: '服务暂不可用，请稍后重试。'
};

export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly requestId = '',
    readonly traceId = ''
  ) {
    super(errorMessages[status] ?? '请求失败，请稍后重试。');
  }
}

export class TransportError extends Error {
  constructor() {
    super('无法连接服务，请检查连接后重试。');
  }
}

export class ContractError extends Error {
  constructor() {
    super('服务响应格式不符合接口约定，请联系管理员。');
  }
}

export function bindSessionExpiry(callback: () => void): void {
  expireSession = callback;
}
export function setCsrfToken(token: string): void {
  csrfToken = token;
}

type RequestOptions = { method?: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'; body?: unknown };

async function fetchResponse(path: string, options: RequestOptions): Promise<Response> {
  const method = options.method ?? 'GET';
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (method !== 'GET') headers['X-CSRF-Token'] = csrfToken;
  if (options.body !== undefined) headers['Content-Type'] = 'application/json';
  try {
    return await fetch(`/api/v1${path}`, {
      method,
      headers,
      credentials: 'include',
      cache: 'no-store',
      signal: AbortSignal.timeout(15_000),
      body: options.body === undefined ? undefined : JSON.stringify(options.body)
    });
  } catch (failure) {
    if (failure instanceof TypeError) throw new TransportError();
    if (failure instanceof DOMException && failure.name === 'TimeoutError')
      throw new TransportError();
    throw failure;
  }
}

async function responseEnvelope(response: Response): Promise<Record<string, unknown>> {
  let envelope: unknown;
  try {
    envelope = await response.json();
  } catch (failure) {
    if (failure instanceof SyntaxError) throw new ContractError();
    throw failure;
  }
  if (typeof envelope !== 'object' || envelope === null || Array.isArray(envelope))
    throw new ContractError();
  const fields = envelope as Record<string, unknown>;
  if (
    typeof fields.code !== 'string' ||
    typeof fields.message !== 'string' ||
    typeof fields.requestId !== 'string' ||
    typeof fields.traceId !== 'string' ||
    !('data' in fields)
  )
    throw new ContractError();
  return fields;
}

export async function request<K extends keyof IdentitySchemas>(
  path: string,
  schema: K,
  options: RequestOptions = {}
): Promise<IdentitySchemas[K]> {
  const response = await fetchResponse(path, options);
  if (response.status === 401) expireSession();
  const envelope = await responseEnvelope(response);
  if (!response.ok)
    throw new ApiError(response.status, String(envelope.requestId), String(envelope.traceId));
  if (!matchesSchema(identitySchemas[schema], envelope.data)) throw new ContractError();
  return envelope.data as IdentitySchemas[K];
}

export function queryString(
  parameters: Record<string, string | number | null | undefined>
): string {
  const query = new URLSearchParams();
  Object.entries(parameters).forEach(([name, parameter]) => {
    if (parameter !== undefined && parameter !== null && parameter !== '')
      query.set(name, String(parameter));
  });
  return query.size ? `?${query}` : '';
}
