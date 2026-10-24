package io.lisops.controlplane.hosts;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.SecurityAccess;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class HostService {
    private final HostRepository hosts;
    private final HostGroupRepository groups;
    private final HostGrantRepository grants;
    private final SecurityAccess access;
    private final AuditWriter audit;

    // Constructor injection keeps host creation, group locking, and creator grants in one transaction;
    // revisit this dependency count if creation is moved into a separate use case.
    public HostService(HostRepository hosts, HostGroupRepository groups, HostGrantRepository grants,
            SecurityAccess access, AuditWriter audit) {
        this.hosts = hosts;
        this.groups = groups;
        this.grants = grants;
        this.access = access;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public HostTypes.Page<HostTypes.Host> page(HostTypes.HostFilter filter) {
        access.requireAction("host:read");
        return hosts.page(filter, access.visibleHostIds());
    }

    @Transactional(readOnly = true)
    public HostTypes.Host find(UUID hostId) {
        access.requireAction("host:read");
        HostTypes.Host host = hosts.find(hostId);
        access.requireHost(hostId);
        return host;
    }

    @Transactional
    public HostTypes.Host create(HostTypes.HostCreate request) {
        access.requireAction("host:write");
        HostValidation.address(request.address());
        lockGroup(request.groupId());
        UUID hostId = UUID.randomUUID();
        try { hosts.insert(hostId, request); }
        catch (DuplicateKeyException duplicate) { throw HostValidation.conflict(); }
        grantCreator(hostId);
        audit.event(actor(), "host:create", hostId.toString(), "SUCCESS");
        return hosts.find(hostId);
    }

    @Transactional
    public HostTypes.Host update(UUID hostId, HostTypes.HostUpdate request) {
        access.requireAction("host:write");
        hosts.find(hostId);
        access.requireHost(hostId);
        HostValidation.address(request.address());
        lockGroup(request.groupId());
        try { hosts.update(hostId, request); }
        catch (DuplicateKeyException duplicate) { throw HostValidation.conflict(); }
        audit.event(actor(), "host:update", hostId.toString(), "SUCCESS");
        return hosts.find(hostId);
    }

    @Transactional
    public void delete(UUID hostId, long version) {
        access.requireAction("host:write");
        hosts.find(hostId);
        access.requireHost(hostId);
        hosts.delete(hostId, version);
        audit.event(actor(), "host:delete", hostId.toString(), "SUCCESS");
    }

    @Transactional
    public void assignGroup(HostTypes.BatchGroup request) {
        access.requireAction("host:write");
        List<UUID> hostIds = request.hosts().stream().map(HostTypes.HostVersion::id).toList();
        if (new HashSet<>(hostIds).size() != hostIds.size()) throw HostValidation.invalid();
        lockGroup(request.groupId());
        List<HostTypes.Host> locked = hosts.lock(hostIds);
        if (locked.size() != hostIds.size()) throw HostValidation.missing();
        access.requireHosts(hostIds);
        for (HostTypes.HostVersion host : request.hosts()) hosts.assignGroup(host, request.groupId());
        for (UUID hostId : hostIds) audit.event(actor(), "host:group", hostId.toString(), "SUCCESS");
    }

    private void lockGroup(UUID groupId) {
        if (groupId != null) groups.lock(groupId);
    }

    private void grantCreator(UUID hostId) {
        var principal = access.current();
        HostTypes.Grant grant = new HostTypes.Grant(UUID.randomUUID(), hostId, principal.userId(), null, principal.userId(), null);
        grants.insert(grant, principal.recoveryGeneration());
        grants.advancePermissions(grant);
        audit.event(actor(), "host:grant", hostId.toString(), "SUCCESS");
    }

    private String actor() { return access.current().userId().toString(); }
}
