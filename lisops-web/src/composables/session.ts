import { shallowRef } from 'vue';
import { ApiError, bindSessionExpiry, request, setCsrfToken } from '../api/client';
import type { Session } from '../generated/identity-hosts-api';

const session = shallowRef<Session | null>(null);
const restoring = shallowRef(true);

function clearSession(): void {
  session.value = null;
  setCsrfToken('');
}

function acceptSession(identity: Session): void {
  session.value = identity;
  setCsrfToken(identity.csrfToken);
}

bindSessionExpiry(clearSession);

async function restoreSession(): Promise<void> {
  try {
    acceptSession(await request('/auth/session', 'Session'));
  } catch (failure) {
    if (!(failure instanceof ApiError && failure.status === 401)) throw failure;
  } finally {
    restoring.value = false;
  }
}

async function login(credentials: { username: string; password: string }): Promise<void> {
  const challenge = await request('/auth/login-nonce', 'LoginNonce');
  acceptSession(
    await request('/auth/login', 'Session', {
      method: 'POST',
      body: { ...credentials, nonce: challenge.nonce }
    })
  );
}

async function logout(): Promise<void> {
  await request('/auth/logout', 'NullResult', { method: 'POST', body: {} });
  clearSession();
}

export function useSession() {
  return {
    session,
    restoring,
    login,
    logout,
    restoreSession,
    can: (permission: string) => session.value?.permissions.includes(permission) ?? false
  };
}
