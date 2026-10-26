package io.lisops.controlplane.registration;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecurityRedis;
import io.lisops.foundation.security.SecuritySecrets;
import java.util.List;
import java.util.UUID;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RegistrationCredentialIssuer {
    private static final DefaultRedisScript<Long> RATE = new DefaultRedisScript<>("""
            local attempts=redis.call('INCR',KEYS[1]);
            if attempts==1 then redis.call('PEXPIRE',KEYS[1],60000); end;
            return attempts;
            """, Long.class);
    private final RegistrationCredentialRepository credentials;
    private final SecurityAccess access;
    private final SecurityRedis redis;
    private final AuditWriter audit;

    public RegistrationCredentialIssuer(RegistrationCredentialRepository credentials, SecurityAccess access,
                                        SecurityRedis redis, AuditWriter audit) {
        this.credentials = credentials;
        this.access = access;
        this.redis = redis;
        this.audit = audit;
    }

    @Transactional
    public IssuedCredential issue(UUID hostId) {
        access.requireAction("credential:issue");
        credentials.requireActiveHost(hostId);
        access.requireHost(hostId);
        String generation = access.current().recoveryGeneration();
        requireRate(hostId, generation);
        UUID id = UUID.randomUUID();
        String secret = SecuritySecrets.randomToken();
        var requested = new RegistrationCredentialRepository.NewCredential(id, hostId,
                SecuritySecrets.sha256(secret), generation, access.current().userId());
        CredentialMetadata metadata = credentials.insert(requested);
        audit.event(access.current().userId().toString(), "credential:issue", id.toString(), "SUCCESS");
        return new IssuedCredential(metadata, "lisreg1." + generation + "." + id + "." + secret);
    }

    private void requireRate(UUID hostId, String generation) {
        Long attempts = redis.eval(RATE, List.of("credential-limit:" + generation + ":" + hostId));
        if (attempts == null) throw new ApiException("AUTH_UNAVAILABLE", "身份服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE);
        if (attempts > 10) {
            audit.denied(access.current().userId().toString(), "credential:issue", hostId.toString(), "DENIED");
            throw new ApiException("CREDENTIAL_RATE_LIMITED", "注册凭证签发过于频繁，请稍后重试", HttpStatus.TOO_MANY_REQUESTS);
        }
    }

    public record IssuedCredential(CredentialMetadata metadata, String secret) {
        @Override public String toString() { return "IssuedCredential[secret=REDACTED]"; }
    }
}
