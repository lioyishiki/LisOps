package io.lisops.controlplane.hosts;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.SecurityAccess;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class HostGrantService {
    private final HostRepository hosts;
    private final HostGrantRepository grants;
    private final SecurityAccess access;
    private final AuditWriter audit;

    public HostGrantService(HostRepository hosts, HostGrantRepository grants, SecurityAccess access, AuditWriter audit) {
        this.hosts = hosts;
        this.grants = grants;
        this.access = access;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<HostTypes.Grant> list(UUID hostId) {
        authorizedHost(hostId);
        return grants.list(hostId, access.current().recoveryGeneration());
    }

    @Transactional
    public HostTypes.Grant create(UUID hostId, HostTypes.GrantCreate request) {
        authorizedMutation(hostId);
        var principal = access.current();
        grants.validateTarget(request, principal.recoveryGeneration());
        UUID grantId = UUID.randomUUID();
        HostTypes.Grant grant = new HostTypes.Grant(grantId, hostId, request.userId(), request.roleId(), principal.userId(), null);
        try { grants.insert(grant, principal.recoveryGeneration()); }
        catch (DuplicateKeyException duplicate) { throw HostValidation.conflict(); }
        grants.advancePermissions(grant);
        audit.event(principal.userId().toString(), "host:grant", hostId + "/" + grantId, "SUCCESS");
        return grants.list(hostId, principal.recoveryGeneration()).stream()
                .filter(created -> created.id().equals(grantId)).findFirst().orElseThrow(HostValidation::missing);
    }

    @Transactional
    public void delete(UUID hostId, UUID grantId) {
        authorizedMutation(hostId);
        var principal = access.current();
        HostTypes.Grant grant = grants.list(hostId, principal.recoveryGeneration()).stream()
                .filter(existing -> existing.id().equals(grantId)).findFirst().orElseThrow(HostValidation::missing);
        grants.delete(grantId, principal.recoveryGeneration());
        grants.advancePermissions(grant);
        audit.event(principal.userId().toString(), "host:revoke", hostId + "/" + grantId, "SUCCESS");
    }

    private void authorizedHost(UUID hostId) {
        access.requireAction("host:grant");
        hosts.find(hostId);
        access.requireHost(hostId);
    }

    private void authorizedMutation(UUID hostId) {
        access.requireAction("host:grant");
        if (hosts.lock(List.of(hostId)).isEmpty()) throw HostValidation.missing();
        access.requireHost(hostId);
    }
}
