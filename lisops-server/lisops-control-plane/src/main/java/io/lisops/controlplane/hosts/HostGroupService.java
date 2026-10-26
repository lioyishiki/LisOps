package io.lisops.controlplane.hosts;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.SecurityAccess;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class HostGroupService {
    private final HostGroupRepository groups;
    private final HostRepository hosts;
    private final SecurityAccess access;
    private final AuditWriter audit;

    public HostGroupService(HostGroupRepository groups, HostRepository hosts, SecurityAccess access, AuditWriter audit) {
        this.groups = groups;
        this.hosts = hosts;
        this.access = access;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<HostTypes.Group> list() {
        access.requireAction("group:read");
        return groups.list(access.visibleHostIds());
    }

    @Transactional(readOnly = true)
    public HostTypes.Group find(UUID groupId) {
        access.requireAction("group:read");
        return groups.find(groupId, access.visibleHostIds());
    }

    @Transactional(readOnly = true)
    public HostTypes.Page<HostTypes.Host> members(UUID groupId, HostTypes.HostFilter filter) {
        access.requireAction("group:read");
        access.requireAction("host:read");
        groups.find(groupId, access.visibleHostIds());
        HostTypes.HostFilter scoped = new HostTypes.HostFilter(filter.page(), filter.size(), filter.sort(),
                filter.order(), groupId, filter.name(), filter.status());
        return hosts.page(scoped, access.visibleHostIds());
    }

    @Transactional
    public HostTypes.Group create(HostTypes.GroupCreate request) {
        access.requireAction("group:write");
        UUID groupId = UUID.randomUUID();
        try { groups.insert(groupId, request.name()); }
        catch (DuplicateKeyException duplicate) { throw HostValidation.conflict(); }
        audit.event(actor(), "group:create", groupId.toString(), "SUCCESS");
        return groups.find(groupId, access.visibleHostIds());
    }

    @Transactional
    public HostTypes.Group update(UUID groupId, HostTypes.GroupUpdate request) {
        access.requireAction("group:write");
        groups.lock(groupId);
        try { groups.update(groupId, request); }
        catch (DuplicateKeyException duplicate) { throw HostValidation.conflict(); }
        audit.event(actor(), "group:update", groupId.toString(), "SUCCESS");
        return groups.find(groupId, access.visibleHostIds());
    }

    @Transactional
    public void delete(UUID groupId, long version) {
        access.requireAction("group:write");
        groups.lock(groupId);
        groups.delete(groupId, version);
        audit.event(actor(), "group:delete", groupId.toString(), "SUCCESS");
    }

    private String actor() { return access.current().userId().toString(); }
}
