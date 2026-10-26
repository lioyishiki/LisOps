package io.lisops.controlplane.identity;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.TrustedRecovery;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collection;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class SecurityAccess {
    private final BrowserSessions sessions;
    private final IdentityRepository identities;
    private final TrustedRecovery recovery;
    private final AccessAudit accessAudit;
    private final java.time.Clock clock;

    // Clock is an authentication authority input; revisit the grouping when another request actor uses it.
    public SecurityAccess(BrowserSessions sessions, IdentityRepository identities, TrustedRecovery recovery, AccessAudit accessAudit, java.time.Clock clock) {
        this.sessions = sessions; this.identities = identities; this.recovery = recovery; this.accessAudit = accessAudit;
        this.clock = clock;
    }
    public record Principal(UUID userId, String username, Set<String> permissions, String recoveryGeneration) {}

    public Principal current() {
        var current = recovery.current();
        var subject = sessions.subject(sessions.token(request()));
        if (!subject.generation().equals(current.generation())) throw BrowserSessions.anonymous();
        var account = identities.account(subject.userId());
        if (account == null || !account.enabled() || !account.generation().equals(current.generation())
                || account.authenticationVersion() != subject.authenticationVersion()) throw BrowserSessions.anonymous();
        if (!identities.sessionActive(subject, clock.instant())) throw BrowserSessions.anonymous();
        request().setAttribute("lisops.auditActor", account.id());
        return new Principal(account.id(), account.username(), Set.copyOf(identities.permissions(account.id())), current.generation());
    }
    UUID auditActor() {
        Object actor = request().getAttribute("lisops.auditActor");
        if (!(actor instanceof UUID id)) throw new IllegalStateException("Audit requires an authenticated request actor");
        return id;
    }
    public void requireAction(String action) {
        Principal principal = current();
        if (!IdentityActions.ALL.contains(action) || !principal.permissions().contains(action)) denied(principal, action, "action");
    }
    public void requireHost(UUID hostId) { requireHosts(Set.of(hostId)); }
    public void requireHosts(Collection<UUID> hostIds) {
        Principal principal = current();
        Set<UUID> allowed = identities.visibleHosts(principal.userId(), principal.recoveryGeneration());
        for (UUID hostId : hostIds) if (!allowed.contains(hostId)) denied(principal, "host:access", hostId.toString());
    }
    public Set<UUID> visibleHostIds() {
        Principal principal = current();
        return Set.copyOf(identities.visibleHosts(principal.userId(), principal.recoveryGeneration()));
    }
    private void denied(Principal principal, String action, String target) {
        accessAudit.denied(principal.userId(), action, target);
        throw new ApiException("FORBIDDEN", "权限不足", HttpStatus.FORBIDDEN);
    }
    private static HttpServletRequest request() {
        return ((org.springframework.web.context.request.ServletRequestAttributes)
                org.springframework.web.context.request.RequestContextHolder.currentRequestAttributes()).getRequest();
    }
}
