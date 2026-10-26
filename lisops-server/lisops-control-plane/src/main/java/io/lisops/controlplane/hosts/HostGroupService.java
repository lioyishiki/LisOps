package io.lisops.controlplane.hosts;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.SecurityAccess;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 协调分组维护、可见成员统计和业务审计。 */
@Service
public class HostGroupService {
    private final HostGroupRepository groups;
    private final HostRepository hosts;
    private final SecurityAccess access;
    private final AuditWriter audit;

    /** 注入分组和主机存储、访问校验与事务审计。 */
    public HostGroupService(HostGroupRepository groups, HostRepository hosts, SecurityAccess access, AuditWriter audit) {
        this.groups = groups;
        this.hosts = hosts;
        this.access = access;
        this.audit = audit;
    }

    /** 验证分组读取动作后返回按资源授权统计的分组列表。 */
    @Transactional(readOnly = true)
    public List<HostTypes.Group> list() {
        access.requireAction("group:read");
        return groups.list(access.visibleHostIds());
    }

    /** 验证分组读取动作后取得分组详情。 */
    @Transactional(readOnly = true)
    public HostTypes.Group find(UUID groupId) {
        access.requireAction("group:read");
        return groups.find(groupId, access.visibleHostIds());
    }

    /** 同时要求分组与主机读取权限，并将请求固定到指定分组与可见主机集合。 */
    @Transactional(readOnly = true)
    public HostTypes.Page<HostTypes.Host> members(UUID groupId, HostTypes.HostFilter filter) {
        access.requireAction("group:read");
        access.requireAction("host:read");
        groups.find(groupId, access.visibleHostIds());
        HostTypes.HostFilter scoped = new HostTypes.HostFilter(filter.page(), filter.size(), filter.sort(),
                filter.order(), groupId, filter.name(), filter.status());
        return hosts.page(scoped, access.visibleHostIds());
    }

    /** 在事务中创建分组，名称重复转换为冲突并写入成功审计。 */
    @Transactional
    public HostTypes.Group create(HostTypes.GroupCreate request) {
        access.requireAction("group:write");
        UUID groupId = UUID.randomUUID();
        try { groups.insert(groupId, request.name()); }
        catch (DuplicateKeyException duplicate) { throw HostValidation.conflict(); }
        audit.event(actor(), "group:create", groupId.toString(), "SUCCESS");
        return groups.find(groupId, access.visibleHostIds());
    }

    /** 先锁定分组，再按版本更新名称并记录成功审计。 */
    @Transactional
    public HostTypes.Group update(UUID groupId, HostTypes.GroupUpdate request) {
        access.requireAction("group:write");
        groups.lock(groupId);
        try { groups.update(groupId, request); }
        catch (DuplicateKeyException duplicate) { throw HostValidation.conflict(); }
        audit.event(actor(), "group:update", groupId.toString(), "SUCCESS");
        return groups.find(groupId, access.visibleHostIds());
    }

    /** 锁定分组后检查空成员与版本条件，删除及审计一起提交。 */
    @Transactional
    public void delete(UUID groupId, long version) {
        access.requireAction("group:write");
        groups.lock(groupId);
        groups.delete(groupId, version);
        audit.event(actor(), "group:delete", groupId.toString(), "SUCCESS");
    }

    /** 取得当前已认证用户标识，用于分组业务审计。 */
    private String actor() { return access.current().userId().toString(); }
}
