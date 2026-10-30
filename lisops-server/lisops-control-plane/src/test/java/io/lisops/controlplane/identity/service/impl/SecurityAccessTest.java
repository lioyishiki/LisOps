package io.lisops.controlplane.identity.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.identity.repository.IdentityRepository;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.identity.validation.IdentityActions;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.TrustedRecovery;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证每次请求重读权限、显式资源授权及多重会话失效条件。 */
class SecurityAccessTest {
    private final BrowserSessions sessions = mock(BrowserSessions.class);
    private final IdentityRepository identities = mock(IdentityRepository.class);
    private final TrustedRecovery recovery = mock(TrustedRecovery.class);
    private final AccessAudit audit = mock(AccessAudit.class);
    private final EntityId userId = nextId();
    private final SecurityAccess access = new SecurityAccessImpl(sessions, identities, recovery, audit, java.time.Clock.systemUTC());

    /** 绑定测试请求，配置当前代际、有效数据库会话及基础权限。 */
    @BeforeEach void prepareSession() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        when(recovery.current()).thenReturn(new TrustedRecovery.Current("current", 1));
        when(sessions.token(any())).thenReturn("token");
        when(sessions.subject("token")).thenReturn(new BrowserSessions.Subject(userId, "current", 3, Long.MAX_VALUE, "session", "csrf"));
        when(identities.account(userId)).thenReturn(account(true, "current", 3));
        when(identities.permissions(userId)).thenReturn(Set.of("host:read", "host:write"));
        when(identities.sessionActive(any(), any())).thenReturn(true);
    }
    /** 解除当前线程请求绑定，防止不同测试共享认证上下文。 */
    @AfterEach void detach() { RequestContextHolder.resetRequestAttributes(); }
    /** 验证动作移除立即生效，不能使用会话或进程内旧权限。 */
    @Test void committedPermissionChangesAreReadAgainInsteadOfUsingSessionOrLocalCache() {
        assertDoesNotThrow(() -> access.requireAction("host:write"));
        when(identities.permissions(userId)).thenReturn(Set.of("host:read"));
        assertEquals("FORBIDDEN", assertThrows(ApiException.class, () -> access.requireAction("host:write")).code());
        verify(audit).denied(userId, "host:write", "action");
    }
    /** 验证管理员也需显式主机授权，混合资源批次整体拒绝。 */
    @Test void administratorStillRequiresExplicitHostGrantAndMixedBatchIsRejected() {
        EntityId allowed = nextId(); EntityId denied = nextId();
        when(identities.permissions(userId)).thenReturn(IdentityActions.ALL);
        when(identities.visibleHosts(userId, "current")).thenReturn(Set.of(allowed));
        assertDoesNotThrow(() -> access.requireHost(allowed));
        assertThrows(ApiException.class, () -> access.requireHosts(Set.of(allowed, denied)));
        assertEquals(Set.of(allowed), access.visibleHostIds());
    }
    /** 验证禁用、认证版本推进和恢复代际变化都使旧会话失效。 */
    @Test void disabledPasswordResetAndRecoveryAllInvalidateExistingSession() {
        when(identities.account(userId)).thenReturn(account(false, "current", 3));
        assertEquals(401, assertThrows(ApiException.class, access::current).status().value());
        when(identities.account(userId)).thenReturn(account(true, "current", 4));
        assertEquals(401, assertThrows(ApiException.class, access::current).status().value());
        when(identities.account(userId)).thenReturn(account(true, "old", 3));
        assertEquals(401, assertThrows(ApiException.class, access::current).status().value());
    }
    /** 验证 Redis 不可用或数据库会话无权威时不会进入权限读取。 */
    @Test void redisFailureAndUncommittedOrRevokedPgSessionNeverReachPermissions() {
        when(identities.sessionActive(any(), any())).thenReturn(false);
        assertEquals(401, assertThrows(ApiException.class, access::current).status().value());
        verify(identities, never()).permissions(userId);
        when(sessions.subject("token")).thenThrow(new ApiException("AUTH_UNAVAILABLE", "身份服务暂时不可用", org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE));
        assertEquals(503, assertThrows(ApiException.class, access::current).status().value());
    }
    /**
     * 构造指定启用状态、恢复代际和认证版本的账户快照。
     *
     * @param enabled 账户是否启用
     * @param generation 目标身份或证明绑定的恢复代际
     * @param authenticationVersion 账户当前认证版本，推进后旧会话失效
     * @return 包含用例指定启用、版本或锁定状态的账户快照
     */
    private IdentityRepository.Account account(boolean enabled, String generation, long authenticationVersion) {
        return new IdentityRepository.Account(userId, "reader", "unused", enabled, 0, authenticationVersion, generation, 0, null);
    }
}
