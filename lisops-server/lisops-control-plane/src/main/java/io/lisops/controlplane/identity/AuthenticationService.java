package io.lisops.controlplane.identity;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.SecuritySecrets;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class AuthenticationService {
    private final IdentityRepository identities;
    private final PasswordHasher hasher;
    private final LoginRateLimiter limiter;
    private final LoginDependencies dependencies;
    private final String unknownHash;

    public AuthenticationService(IdentityRepository identities, PasswordHasher hasher, LoginRateLimiter limiter, LoginDependencies dependencies) {
        this.identities = identities; this.hasher = hasher; this.limiter = limiter; this.dependencies = dependencies;
        unknownHash = hasher.hash(SecuritySecrets.randomToken());
    }
    public record LoginIdentity(String username, String password, String source) {
        @Override public String toString() { return "LoginIdentity[REDACTED]"; }
    }
    public record LoginResult(BrowserSessions.Issued session, SecurityAccess.Principal principal) {
        @Override public String toString() { return "LoginResult[REDACTED]"; }
    }
    public static class LoginRejected extends ApiException {
        public LoginRejected() { super("AUTH_FAILED", "账号或密码错误，或当前无法登录", HttpStatus.UNAUTHORIZED); }
    }

    @Transactional(noRollbackFor = LoginRejected.class)
    public LoginResult login(LoginIdentity request) {
        String generation = dependencies.recovery().current().generation();
        var reservation = limiter.reserve(request.username(), request.source());
        var account = identities.accountForLogin(request.username());
        boolean passwordMatches = hasher.matches(request.password(), account == null ? unknownHash : account.passwordHash());
        if (!eligible(account, generation) || !passwordMatches) {
            reject(account, generation);
            limiter.failed(reservation);
            throw new LoginRejected();
        }
        identities.clearLoginFailures(account.id());
        var issued = dependencies.sessions().issue(account.id(), generation, account.authenticationVersion());
        revokeIfRolledBack(issued);
        identities.createSession(issued, account, dependencies.clock().instant());
        dependencies.audit().event(account.id().toString(), "auth:login", "session", "SUCCESS");
        limiter.succeeded(reservation);
        return new LoginResult(issued, new SecurityAccess.Principal(account.id(), account.username(),
                java.util.Set.copyOf(identities.permissions(account.id())), generation));
    }

    private boolean eligible(IdentityRepository.Account account, String generation) {
        if (account == null || !account.enabled() || !account.generation().equals(generation)) return false;
        if (account.lockedUntil() == null) return true;
        if (dependencies.clock().instant().isBefore(account.lockedUntil())) return false;
        identities.resetExpiredLock(account.id());
        return true;
    }
    private void reject(IdentityRepository.Account account, String generation) {
        if (account != null && account.enabled() && account.generation().equals(generation)
                && (account.lockedUntil() == null || !dependencies.clock().instant().isBefore(account.lockedUntil()))) {
            var refreshed = identities.accountForLogin(account.username());
            identities.failedLogin(refreshed, dependencies.clock().instant());
        }
        dependencies.audit().denied("anonymous", "auth:login", "session", "FAILURE");
    }

    private void revokeIfRolledBack(BrowserSessions.Issued issued) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) return;
                try { dependencies.sessions().revoke(issued.token()); }
                catch (ApiException unavailable) {
                    // Missing PG session authority already denies this token; cleanup can await its bounded Redis TTL.
                    org.slf4j.LoggerFactory.getLogger(AuthenticationService.class).warn("event=orphan_session_cleanup_pending");
                }
            }
        });
    }
}
