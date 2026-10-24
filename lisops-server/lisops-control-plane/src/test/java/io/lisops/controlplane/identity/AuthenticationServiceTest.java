package io.lisops.controlplane.identity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import io.lisops.controlplane.audit.AuditWriter;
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

class AuthenticationServiceTest {
    private static final String PASSWORD = "SYNTHETIC-password-1234";
    private final UUID userId = UUID.randomUUID();
    private final Instant now = Instant.parse("2030-01-01T00:00:00Z");
    private final IdentityRepository identities = mock(IdentityRepository.class);
    private final PasswordHasher hasher = new PasswordHasher();
    private final LoginRateLimiter limiter = mock(LoginRateLimiter.class);
    private final TrustedRecovery recovery = mock(TrustedRecovery.class);
    private final BrowserSessions sessions = mock(BrowserSessions.class);
    private final AuditWriter audit = mock(AuditWriter.class);

    @Test void unknownWrongDisabledAndLockedAccountsReturnTheSameFailure() {
        var service = service();
        for (var account : java.util.Arrays.asList(null, account(true, 0, null), account(false, 0, null), account(true, 5, now.plusSeconds(1)))) {
            when(identities.accountForLogin("reader")).thenReturn(account);
            var rejection = assertThrows(AuthenticationService.LoginRejected.class, () -> service.login(request("wrong-password-1234")));
            assertEquals("AUTH_FAILED", rejection.code());
            assertEquals(401, rejection.status().value());
        }
        verify(sessions, never()).issue(any(), anyString(), anyLong());
    }
    @Test void correctPasswordRemainsRejectedUntilTheLockBoundary() {
        var service = service();
        when(identities.accountForLogin("reader")).thenReturn(account(true, 5, now.plusNanos(1)));
        assertThrows(AuthenticationService.LoginRejected.class, () -> service.login(request(PASSWORD)));
        verify(sessions, never()).issue(any(), anyString(), anyLong());
        when(identities.accountForLogin("reader")).thenReturn(account(true, 5, now));
        var issued = new BrowserSessions.Issued("token", "csrf", UUID.randomUUID());
        when(sessions.issue(userId, "current", 0)).thenReturn(issued);
        assertEquals(issued, service.login(request(PASSWORD)).session());
        verify(identities).resetExpiredLock(userId);
        verify(identities).createSession(eq(issued), any(), eq(now));
    }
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
    private AuthenticationService service() {
        when(recovery.current()).thenReturn(new TrustedRecovery.Current("current", 1));
        when(limiter.reserve(anyString(), anyString())).thenReturn(List.of("account-limit", "source-limit"));
        when(identities.permissions(userId)).thenReturn(Set.of("host:read"));
        return new AuthenticationService(identities, hasher, limiter, new LoginDependencies(recovery, sessions, audit, Clock.fixed(now, ZoneOffset.UTC)));
    }
    private IdentityRepository.Account account(boolean enabled, int failures, Instant lockedUntil) {
        return new IdentityRepository.Account(userId, "reader", hasher.hash(PASSWORD), enabled, 0, 0, "current", failures, lockedUntil);
    }
    private AuthenticationService.LoginIdentity request(String password) { return new AuthenticationService.LoginIdentity("reader", password, "source"); }
}
