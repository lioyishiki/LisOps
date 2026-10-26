package io.lisops.controlplane.registration;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RegistrationCredentialService {
    private final RegistrationCredentialRepository credentials;
    private final SecurityAccess access;
    private final AuditWriter audit;

    public RegistrationCredentialService(RegistrationCredentialRepository credentials, SecurityAccess access, AuditWriter audit) {
        this.credentials = credentials;
        this.access = access;
        this.audit = audit;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public RegistrationCredentialRepository.CredentialPage list(UUID hostId, int page, int size) {
        authorize(hostId, "credential:read");
        if (page < 1 || page > 100000 || size < 1 || size > 100) {
            throw new ApiException("INVALID_ARGUMENT", "分页参数不符合约束", HttpStatus.BAD_REQUEST);
        }
        credentials.expire(hostId);
        return credentials.list(hostId, page, size);
    }

    @Transactional
    public CredentialMetadata detail(UUID hostId, UUID id) {
        authorize(hostId, "credential:read");
        credentials.expire(hostId);
        return credentials.metadata(id, hostId);
    }

    @Transactional
    public CredentialMetadata revoke(UUID hostId, UUID id) {
        authorize(hostId, "credential:revoke");
        credentials.expire(hostId);
        CredentialMetadata before = credentials.metadata(id, hostId);
        if ("REVOKED".equals(before.status())) return before;
        if (!"ISSUED".equals(before.status())) throw conflict();
        boolean changed = credentials.revoke(id, hostId);
        CredentialMetadata after = credentials.metadata(id, hostId);
        if (!"REVOKED".equals(after.status())) throw conflict();
        if (changed) audit.event(access.current().userId().toString(), "credential:revoke", id.toString(), "SUCCESS");
        return after;
    }

    private void authorize(UUID hostId, String action) {
        access.requireAction(action);
        credentials.requireActiveHost(hostId);
        access.requireHost(hostId);
    }

    private static ApiException conflict() {
        return new ApiException("CREDENTIAL_STATE_CONFLICT", "注册凭证状态不允许撤销", HttpStatus.CONFLICT);
    }
}
