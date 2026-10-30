// 认证接口：会话与登录挑战使用同一传输边界，令牌同步仍由会话模块负责。
import { request } from './client';
import type { LoginNonce, LoginRequest, Session } from '../generated/identity-hosts-api';

/** 恢复服务端当前会话，不在客户端推断身份。 */
export function getSession(): Promise<Session> {
  return request('/auth/session', 'Session');
}

/** 获取一次性挑战，避免登录凭据脱离服务端签发的上下文。 */
export function getLoginNonce(): Promise<LoginNonce> {
  return request('/auth/login-nonce', 'LoginNonce');
}

/** 发送凭据和挑战；调用方只在成功后接收新会话。 */
export function loginWithNonce(credentials: LoginRequest): Promise<Session> {
  return request('/auth/login', 'Session', { method: 'POST', body: credentials });
}

/** 撤销服务端会话，成功前保留本地身份以展示失败。 */
export function revokeSession(): Promise<null> {
  return request('/auth/logout', 'NullResult', { method: 'POST', body: {} });
}
