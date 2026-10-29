package io.lisops.controlplane.identity.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.identity.dto.AuthenticationTypes;
import io.lisops.controlplane.identity.integration.LoginRateLimiter;
import io.lisops.controlplane.identity.repository.IdentityRepository;
import io.lisops.controlplane.identity.service.AuthenticationService;
import io.lisops.controlplane.identity.validation.LoginRejected;
import io.lisops.controlplane.identity.validation.PasswordHasher;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.TrustedRecovery;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 验证统一登录拒绝、精确锁定边界与事务回滚会话清理。 */
class AuthenticationServiceTest {
    private static final String PASSWORD = "SYNTHETIC-password-1234";
    private final EntityId userId = nextId();
    private final Instant now = Instant.parse("2030-01-01T00:00:00Z");
    private final IdentityRepository identities = mock(IdentityRepository.class);
    private final PasswordHasher hasher = new PasswordHasher();
    private final LoginRateLimiter limiter = mock(LoginRateLimiter.class);
    private final TrustedRecovery recovery = mock(TrustedRecovery.class);
    private final BrowserSessions sessions = mock(BrowserSessions.class);
    private final AuditWriter audit = mock(AuditWriter.class);

    /** 验证未知、错密、禁用和锁定账户公开失败一致，且不签发会话。 */
    @Test void unknownWrongDisabledAndLockedAccountsReturnTheSameFailure() {
        var service = service();
        for (var account : java.util.Arrays.asList(null, account(true, 0, null), account(false, 0, null), account(true, 5, now.plusSeconds(1)))) {
            when(identities.accountForLogin("reader")).thenReturn(account);
            var rejection = assertThrows(LoginRejected.class, () -> service.login(request("wrong-password-1234")));
            assertEquals("AUTH_FAILED", rejection.code());
            assertEquals(401, rejection.status().value());
        }
        verify(sessions, never()).issue(any(), anyString(), anyLong());
    }
    /** 验证正确密码在锁定截止前仍拒绝，恰到边界才允许登录。 */
    @Test void correctPasswordRemainsRejectedUntilTheLockBoundary() {
        var service = service();
        when(identities.accountForLogin("reader")).thenReturn(account(true, 5, now.plusNanos(1)));
        assertThrows(LoginRejected.class, () -> service.login(request(PASSWORD)));
        verify(sessions, never()).issue(any(), anyString(), anyLong());
        when(identities.accountForLogin("reader")).thenReturn(account(true, 5, now));
        var issued = new BrowserSessions.Issued("token", "csrf", UUID.randomUUID());
        when(sessions.issue(userId, "current", 0)).thenReturn(issued);
        assertEquals(issued, service.login(request(PASSWORD)).session());
        verify(identities).resetExpiredLock(userId);
        verify(identities).createSession(eq(issued), any(), eq(now));
    }
    /** 注入登录审计失败并触发回滚回调，验证新 Redis 会话被撤销。 */
    @Test void rollbackCallbackRevokesRedisSessionWhenAuditFailsBeforeLoginReturns() {
        var service = service();
        when(identities.accountForLogin("reader")).thenReturn(account(true, 0, null));
        var issued = new BrowserSessions.Issued("token", "csrf", UUID.randomUUID());
        when(sessions.issue(userId, "current", 0)).thenReturn(issued);
        doThrow(new DataAccessResourceFailureException("synthetic audit failure")).when(audit).event(anyString(), anyString(), anyString(), anyString());
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThrows(DataAccessResourceFailureException.class, () -> service.login(request(PASSWORD)));
            TransactionSynchronizationManager.getSynchronizations().forEach(callback -> callback.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            verify(sessions).revoke("token");
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
    }
    /**
     * 构造固定时钟与当前代际的认证服务，并提供可控限流依赖。
     *
     * @return 已装配可控恢复、时钟及认证依赖的登录服务
     */
    private AuthenticationService service() {
        when(recovery.current()).thenReturn(new TrustedRecovery.Current("current", 1));
        when(limiter.reserve(anyString(), anyString())).thenReturn(List.of("account-limit", "source-limit"));
        when(identities.permissions(userId)).thenReturn(Set.of("host:read"));
        return new AuthenticationServiceImpl(identities, hasher, limiter, new LoginDependencies(recovery, sessions, audit, Clock.fixed(now, ZoneOffset.UTC)));
    }
    /**
     * 构造带真实密码摘要及指定启用、失败与锁定状态的账户。
     *
     * @param enabled 账户是否启用
     * @param failures 账户已累计的失败登录次数
     * @param lockedUntil 账户锁定截止时刻；未锁定时为 null
     * @return 包含用例指定启用、版本或锁定状态的账户快照
     */
    private IdentityRepository.Account account(boolean enabled, int failures, Instant lockedUntil) {
        return new IdentityRepository.Account(userId, "reader", hasher.hash(PASSWORD), enabled, 0, 0, "current", failures, lockedUntil);
    }
    /**
     * 构造固定测试账户和来源的密码认证请求。
     *
     * @param password 待按密码策略校验或验证的密码明文，禁止记录日志
     * @return 用例指定用户名、密码和来源的登录服务请求
     */
    private AuthenticationTypes.LoginIdentity request(String password) { return new AuthenticationTypes.LoginIdentity("reader", password, "source"); }
}
