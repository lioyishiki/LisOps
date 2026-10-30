// 浏览器 API 边界：统一携带会话与 CSRF 信息，验证响应合同并转换可展示的错误。
import { identitySchemas, type IdentitySchemas } from '../generated/identity-hosts-api';
import { matchesSchema } from './schema';
import { matchesRequest } from './request-contract';

let csrfToken = '';
// 会话模块绑定前使用空回调，避免请求层初始化时依赖尚未建立的会话状态。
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

/** 业务请求失败：保留安全的状态码和关联 ID，不展示后端异常原文。 */
export class ApiError extends Error {
  /** 构造可供页面统一展示的错误，不保存凭据或原始服务异常。 */
  constructor(
    readonly status: number,
    readonly requestId = '',
    readonly traceId = ''
  ) {
    super(errorMessages[status] ?? '请求失败，请稍后重试。');
  }
}

/** 连接或请求超时错误，用于页面区分网络问题与业务拒绝。 */
export class TransportError extends Error {
  /** 构造可供页面统一展示的错误，不保存凭据或原始服务异常。 */
  constructor() {
    super('无法连接服务，请检查连接后重试。');
  }
}

/** 响应结构不满足接口合同，防止页面静默使用不完整数据。 */
export class ContractError extends Error {
  /** 构造可供页面统一展示的错误，不保存凭据或原始服务异常。 */
  constructor() {
    super('服务响应格式不符合接口约定，请联系管理员。');
  }
}

/** 注册会话失效回调，使任何业务请求的未登录响应都能清理共享身份。 */
export function bindSessionExpiry(callback: () => void): void {
  expireSession = callback;
}
/** 同步当前会话的 CSRF 令牌，供后续写请求携带。 */
export function setCsrfToken(token: string): void {
  csrfToken = token;
}

type RequestOptions = { method?: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'; body?: unknown };

/** 发送带 Cookie、超时和防缓存设置的业务请求，并将网络失败转换为安全错误。 */
async function fetchResponse(path: string, options: RequestOptions): Promise<Response> {
  const method = options.method ?? 'GET';
  const headers: Record<string, string> = { Accept: 'application/json' };
  // 写请求必须携带当前会话绑定的 CSRF 令牌，浏览器 Cookie 由 fetch 自动处理。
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

/** 解析并校验统一响应信封，缺失关联字段或非对象响应均拒绝进入业务层。 */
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

/** 执行业务请求，处理会话失效和 HTTP 错误，并按指定 schema 校验成功数据。 */
export async function request<K extends keyof IdentitySchemas>(
  path: string,
  schema: K,
  options: RequestOptions = {}
): Promise<IdentitySchemas[K]> {
  try {
    if (!matchesRequest(path, options.method ?? 'GET', options.body)) throw new ApiError(400);
  } catch (failure) {
    if (failure instanceof URIError) throw new ApiError(400);
    throw failure;
  }
  const response = await fetchResponse(path, options);
  // 未登录响应先清除共享身份，防止页面继续按过期权限显示操作入口。
  if (response.status === 401) expireSession();
  const envelope = await responseEnvelope(response);
  if (!response.ok)
    throw new ApiError(response.status, String(envelope.requestId), String(envelope.traceId));
  if (!matchesSchema(identitySchemas[schema], envelope.data)) throw new ContractError();
  return envelope.data as IdentitySchemas[K];
}

/** 编码查询条件，省略未设置或空字符串字段，同时保留合法的数值零。 */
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
