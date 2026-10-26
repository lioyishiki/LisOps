package io.lisops.controlplane.identity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.TrustedRecovery;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class SecurityAccessTest {
    private final BrowserSessions sessions = mock(BrowserSessions.class);
    private final IdentityRepository identities = mock(IdentityRepository.class);
    private final TrustedRecovery recovery = mock(TrustedRecovery.class);
    private final AccessAudit audit = mock(AccessAudit.class);
    private final UUID userId = UUID.randomUUID();
    private final SecurityAccess access = new SecurityAccess(sessions, identities, recovery, audit, java.time.Clock.systemUTC());

    @BeforeEach void prepareSession() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        when(recovery.current()).thenReturn(new TrustedRecovery.Current("current", 1));
        when(sessions.token(any())).thenReturn("token");
        when(sessions.subject("token")).thenReturn(new BrowserSessions.Subject(userId, "current", 3, Long.MAX_VALUE, "session", "csrf"));
        when(identities.account(userId)).thenReturn(account(true, "current", 3));
        when(identities.permissions(userId)).thenReturn(Set.of("host:read", "host:write"));
        when(identities.sessionActive(any(), any())).thenReturn(true);
    }
    @AfterEach void detach() { RequestContextHolder.resetRequestAttributes(); }
    @Test void committedPermissionChangesAreReadAgainInsteadOfUsingSessionOrLocalCache() {
        assertDoesNotThrow(() -> access.requireAction("host:write"));
        when(identities.permissions(userId)).thenReturn(Set.of("host:read"));
        assertEquals("FORBIDDEN", assertThrows(ApiException.class, () -> access.requireAction("host:write")).code());
        verify(audit).denied(userId, "host:write", "action");
    }
    @Test void administratorStillRequiresExplicitHostGrantAndMixedBatchIsRejected() {
        UUID allowed = UUID.randomUUID(); UUID denied = UUID.randomUUID();
        when(identities.permissions(userId)).thenReturn(IdentityActions.ALL);
        when(identities.visibleHosts(userId, "current")).thenReturn(Set.of(allowed));
        assertDoesNotThrow(() -> access.requireHost(allowed));
        assertThrows(ApiException.class, () -> access.requireHosts(Set.of(allowed, denied)));
        assertEquals(Set.of(allowed), access.visibleHostIds());
    }
    @Test void disabledPasswordResetAndRecoveryAllInvalidateExistingSession() {
        when(identities.account(userId)).thenReturn(account(false, "current", 3));
        assertEquals(401, assertThrows(ApiException.class, access::current).status().value());
        when(identities.account(userId)).thenReturn(account(true, "current", 4));
        assertEquals(401, assertThrows(ApiException.class, access::current).status().value());
        when(identities.account(userId)).thenReturn(account(true, "old", 3));
        assertEquals(401, assertThrows(ApiException.class, access::current).status().value());
    }
    @Test void redisFailureAndUncommittedOrRevokedPgSessionNeverReachPermissions() {
        when(identities.sessionActive(any(), any())).thenReturn(false);
        assertEquals(401, assertThrows(ApiException.class, access::current).status().value());
        verify(identities, never()).permissions(userId);
        when(sessions.subject("token")).thenThrow(new ApiException("AUTH_UNAVAILABLE", "身份服务暂时不可用", org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE));
        assertEquals(503, assertThrows(ApiException.class, access::current).status().value());
    }
    private IdentityRepository.Account account(boolean enabled, String generation, long authenticationVersion) {
        return new IdentityRepository.Account(userId, "reader", "unused", enabled, 0, authenticationVersion, generation, 0, null);
    }
}
