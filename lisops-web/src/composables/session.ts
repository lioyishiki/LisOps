// 共享会话状态：同步登录身份与 CSRF 令牌，供导航和页面动作权限判断使用。
import { shallowRef } from 'vue';
import { ApiError, bindSessionExpiry, request, setCsrfToken } from '../api/client';
import type { Session } from '../generated/identity-hosts-api';

const session = shallowRef<Session | null>(null);
const restoring = shallowRef(true);

/** 清空共享身份及 CSRF 令牌，避免失效会话继续驱动页面操作。 */
function clearSession(): void {
  session.value = null;
  setCsrfToken('');
}

/** 同时接收服务端身份和会话绑定令牌，保持页面权限与写请求一致。 */
function acceptSession(identity: Session): void {
  session.value = identity;
  setCsrfToken(identity.csrfToken);
}

bindSessionExpiry(clearSession);

/** 从服务端恢复当前身份；仅允许未登录结果作为正常空会话返回。 */
async function restoreSession(): Promise<void> {
  try {
    acceptSession(await request('/auth/session', 'Session'));
  } catch (failure) {
    if (!(failure instanceof ApiError && failure.status === 401)) throw failure;
  } finally {
    restoring.value = false;
  }
}

/** 先取得一次性登录挑战，再提交凭据并接收服务端签发的会话。 */
async function login(credentials: { username: string; password: string }): Promise<void> {
  const challenge = await request('/auth/login-nonce', 'LoginNonce');
  acceptSession(
    await request('/auth/login', 'Session', {
      method: 'POST',
      body: { ...credentials, nonce: challenge.nonce }
    })
  );
}

/** 通知服务端撤销当前会话，成功后清理浏览器内存中的身份。 */
async function logout(): Promise<void> {
  await request('/auth/logout', 'NullResult', { method: 'POST', body: {} });
  clearSession();
}

/** 向页面暴露共享会话及动作权限判断；最终资源授权仍由服务端执行。 */
export function useSession() {
  return {
    session,
    restoring,
    login,
    logout,
    restoreSession,
    // 仅控制页面动作是否可用，服务端仍会重新核对动作与资源权限。
    can: (permission: string) => session.value?.permissions.includes(permission) ?? false
  };
}
