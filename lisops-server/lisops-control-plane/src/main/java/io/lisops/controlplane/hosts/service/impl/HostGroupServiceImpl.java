package io.lisops.controlplane.hosts.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.repository.HostGroupRepository;
import io.lisops.controlplane.hosts.repository.HostRepository;
import io.lisops.controlplane.hosts.service.HostGroupService;
import io.lisops.controlplane.hosts.validation.HostValidation;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 协调分组维护、可见成员统计和业务审计。 */
@Service("hostGroupService")
public class HostGroupServiceImpl implements HostGroupService {
    private final SnowflakeIds ids;
    private final HostGroupRepository groups;
    private final HostRepository hosts;
    private final SecurityAccess access;
    private final AuditWriter audit;

    /**
     * 注入分组和主机存储、访问校验与事务审计。
     *
     * @param groups 用于分组查询、版本更新和行锁的仓储
     * @param hosts 用于资产查询和稳定行锁的主机仓储
     * @param access 逐请求读取权威状态的动作与主机资源授权组件
     * @param audit 写入固定标识符事件的事务审计服务
     * @param ids 使用共享数据库租约的雪花实体发号组件
     */
    public HostGroupServiceImpl(HostGroupRepository groups, HostRepository hosts, SecurityAccess access, AuditWriter audit, SnowflakeIds ids) {
        this.ids = ids;
        this.groups = groups;
        this.hosts = hosts;
        this.access = access;
        this.audit = audit;
    }

    /**
     * 要求分组读取动作权限，并按当前可见主机范围裁剪分组列表。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional(readOnly = true)
    public List<HostTypes.Group> list() {
        access.requireAction("group:read");
        return groups.list(access.visibleHostIds());
    }

    /**
     * 要求分组读取动作权限，并通过当前可见主机范围约束分组查询。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional(readOnly = true)
    public HostTypes.Group find(EntityId groupId) {
        access.requireAction("group:read");
        return groups.find(groupId, access.visibleHostIds());
    }

    /**
     * 同时校验分组和主机读取动作，只分页返回当前资源范围内的分组成员。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional(readOnly = true)
    public HostTypes.Page<HostTypes.Host> members(EntityId groupId, HostTypes.HostFilter filter) {
        access.requireAction("group:read");
        access.requireAction("host:read");
        groups.find(groupId, access.visibleHostIds());
        HostTypes.HostFilter scoped = new HostTypes.HostFilter(filter.page(), filter.size(), filter.sort(),
                filter.order(), groupId, filter.name(), filter.status());
        return hosts.page(scoped, access.visibleHostIds());
    }

    /**
     * 要求分组写入权限，在同一事务内创建雪花身份分组并记录审计。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional
    public HostTypes.Group create(HostTypes.GroupCreate request) {
        access.requireAction("group:write");
        EntityId groupId = new EntityId(ids.generate());
        try { groups.insert(groupId, request.name()); }
        catch (DuplicateKeyException duplicate) { throw HostValidation.conflict(); }
        audit.event(actor(), "group:create", groupId.toString(), "SUCCESS");
        return groups.find(groupId, access.visibleHostIds());
    }

    /**
     * 持有分组行锁完成版本更新与审计，避免并发成员变更或删除交错。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional
    public HostTypes.Group update(EntityId groupId, HostTypes.GroupUpdate request) {
        access.requireAction("group:write");
        groups.lock(groupId);
        try { groups.update(groupId, request); }
        catch (DuplicateKeyException duplicate) { throw HostValidation.conflict(); }
        audit.event(actor(), "group:update", groupId.toString(), "SUCCESS");
        return groups.find(groupId, access.visibleHostIds());
    }

    /**
     * 锁定分组后执行版本和成员约束检查，删除结果与审计在同一事务提交。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional
    public void delete(EntityId groupId, long version) {
        access.requireAction("group:write");
        groups.lock(groupId);
        groups.delete(groupId, version);
        audit.event(actor(), "group:delete", groupId.toString(), "SUCCESS");
    }

    /**
     * 取得当前已认证用户标识，用于分组业务审计。
     *
     * @return 当前已认证请求用户 实体 ID 的文本形式
     */
    private String actor() { return access.current().userId().toString(); }
}
