package io.lisops.controlplane.identity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.TrustedRecovery;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class PermissionMatrixTest {
    private static final UUID H1 = UUID.fromString("00000000-0000-0000-0000-000000000101");
    private static final UUID H2 = UUID.fromString("00000000-0000-0000-0000-000000000102");
    private static final UUID USER = UUID.fromString("00000000-0000-0000-0000-000000000201");
    record Identity(String name, Set<String> permissions, Set<UUID> hosts, boolean authenticated) {}
    record Scenario(Identity identity, String action, UUID host, int expectedStatus) {}

    static Stream<Scenario> scenarios() {
        List<Identity> identities = List.of(new Identity("anonymous", Set.of(), Set.of(), false),
                new Identity("no-role", Set.of(), Set.of(), true),
                new Identity("reader-h1", Set.of("host:read"), Set.of(H1), true),
                new Identity("writer-h1", Set.of("host:read", "host:write", "credential:issue"), Set.of(H1), true),
                new Identity("writer-h2", Set.of("host:read", "host:write", "credential:issue"), Set.of(H2), true),
                new Identity("admin-explicit-h1", IdentityActions.ALL, Set.of(H1), true));
        return identities.stream().flatMap(identity -> List.of("host:read", "host:write", "host:grant", "credential:issue")
                .stream().flatMap(action -> List.of(H1, H2).stream().map(host -> new Scenario(identity, action, host,
                        !identity.authenticated() ? 401 : identity.permissions().contains(action) && identity.hosts().contains(host) ? 200 : 403))));
    }

    @ParameterizedTest @MethodSource("scenarios")
    void everyIdentityActionAndResourceCombinationGuardsTheSideEffect(Scenario scenario) {
        var access = accessFor(scenario.identity());
        var writes = new AtomicInteger();
        if (scenario.expectedStatus() == 200) {
            assertDoesNotThrow(() -> guardedMutation(access, scenario, writes));
            assertEquals(1, writes.get());
        } else {
            ApiException rejection = assertThrows(ApiException.class, () -> guardedMutation(access, scenario, writes));
            assertEquals(scenario.expectedStatus(), rejection.status().value());
            assertEquals(0, writes.get());
        }
    }
    @AfterEach void detach() { RequestContextHolder.resetRequestAttributes(); }
    private static void guardedMutation(SecurityAccess access, Scenario scenario, AtomicInteger writes) {
        access.requireAction(scenario.action());
        access.requireHost(scenario.host());
        writes.incrementAndGet();
    }
    private static SecurityAccess accessFor(Identity identity) {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        var sessions = mock(BrowserSessions.class);
        var identities = mock(IdentityRepository.class);
        var recovery = mock(TrustedRecovery.class);
        when(recovery.current()).thenReturn(new TrustedRecovery.Current("current", 1));
        when(sessions.token(any())).thenReturn("token");
        if (!identity.authenticated()) when(sessions.subject("token")).thenThrow(BrowserSessions.anonymous());
        else when(sessions.subject("token")).thenReturn(new BrowserSessions.Subject(USER, "current", 0, Long.MAX_VALUE, UUID.randomUUID().toString(), "csrf"));
        when(identities.account(USER)).thenReturn(new IdentityRepository.Account(USER, identity.name(), "unused", true, 0, 0, "current", 0, null));
        when(identities.sessionActive(any(), any())).thenReturn(true);
        when(identities.permissions(USER)).thenReturn(identity.permissions());
        when(identities.visibleHosts(USER, "current")).thenReturn(identity.hosts());
        return new SecurityAccess(sessions, identities, recovery, mock(AccessAudit.class), Clock.systemUTC());
    }
}
