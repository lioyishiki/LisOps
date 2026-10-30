package io.lisops.controlplane.hosts.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.audit.service.HostOperationChangeWriter;
import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.repository.HostGrantRepository;
import io.lisops.controlplane.hosts.repository.HostGroupRepository;
import io.lisops.controlplane.hosts.repository.HostRepository;
import io.lisops.controlplane.hosts.service.HostService;
import io.lisops.controlplane.hosts.validation.HostValidation;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.util.HashSet;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 协调主机资产维护、分组锁定、创建者授权与事务审计。 */
@Service("hostService")
public class HostServiceImpl implements HostService {
    private final SnowflakeIds ids;
    private final HostRepository hosts;
    private final HostGroupRepository groups;
    private final HostGrantRepository grants;
    private final SecurityAccess access;
    private final AuditWriter audit;
    private final HostOperationChangeWriter changes;

    // 这些构造依赖用于把资产创建、分组锁定和创建者授权放在同一事务中；
    // 若资产创建拆为独立用例，再重新审视构造依赖数量。
    /**
     * 注入资产、分组、授权和审计依赖，保证创建主机与创建者授权原子提交。
     *
     * @param hosts 用于资产查询和稳定行锁的主机仓储
     * @param groups 用于分组查询、版本更新和行锁的仓储
     * @param grants 持久化显式主机授权并推进权限版本的仓储
     * @param access 逐请求读取权威状态的动作与主机资源授权组件
     * @param audit 写入固定标识符事件的事务审计服务
     * @param changes 在相同事务保存真实主机变更的诊断来源
     * @param ids 使用共享数据库租约的雪花实体发号组件
     */
    public HostServiceImpl(HostRepository hosts, HostGroupRepository groups, HostGrantRepository grants,
            SecurityAccess access, AuditWriter audit, HostOperationChangeWriter changes, SnowflakeIds ids) {
        this.ids = ids;
        this.hosts = hosts;
        this.groups = groups;
        this.grants = grants;
        this.access = access;
        this.audit = audit;
        this.changes = changes;
    }

    /**
     * 要求主机读取动作权限，并按当前可见资源范围执行分页查询。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional(readOnly = true)
    public HostTypes.Page<HostTypes.Host> page(HostTypes.HostFilter filter) {
        access.requireAction("host:read");
        return hosts.page(filter, access.visibleHostIds());
    }

    /**
     * 核对主机读取动作与目标资源权限后返回资产详情。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional(readOnly = true)
    public HostTypes.Host find(EntityId hostId) {
        access.requireAction("host:read");
        HostTypes.Host host = hosts.find(hostId);
        access.requireHost(hostId);
        return host;
    }

    /**
     * 锁定可选分组，在同一事务内创建资产、授予创建者访问权并记录变更。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional
    public HostTypes.Host create(HostTypes.HostCreate request) {
        access.requireAction("host:write");
        HostValidation.address(request.address());
        lockGroup(request.groupId());
        EntityId hostId = new EntityId(ids.generate());
        try { hosts.insert(hostId, request); }
        catch (DuplicateKeyException duplicate) { throw HostValidation.conflict(); }
        grantCreator(hostId);
        changes.record(hostId,"host:create",hostId,java.util.Map.of("hostId",hostId.toString()));
        return hosts.find(hostId);
    }

    /**
     * 校验动作与主机资源权限后锁定目标分组，原子更新资产版本与变更事实。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional
    public HostTypes.Host update(EntityId hostId, HostTypes.HostUpdate request) {
        access.requireAction("host:write");
        hosts.find(hostId);
        access.requireHost(hostId);
        HostValidation.address(request.address());
        lockGroup(request.groupId());
        try { hosts.update(hostId, request); }
        catch (DuplicateKeyException duplicate) { throw HostValidation.conflict(); }
        changes.record(hostId,"host:update",hostId,java.util.Map.of("version",request.version()+1));
        return hosts.find(hostId);
    }

    /**
     * 校验动作和主机资源权限后按版本软删除资产，并原子记录变更事实。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional
    public void delete(EntityId hostId, long version) {
        access.requireAction("host:write");
        hosts.find(hostId);
        access.requireHost(hostId);
        hosts.delete(hostId, version);
        changes.record(hostId,"host:delete",hostId,java.util.Map.of("version",version+1));
    }

    /**
     * 锁定分组及整批主机，完整验证资源范围后才执行版本更新，避免部分成功。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional
    public void assignGroup(HostTypes.BatchGroup request) {
        access.requireAction("host:write");
        List<EntityId> hostIds = request.hosts().stream().map(HostTypes.HostVersion::id).toList();
        if (new HashSet<>(hostIds).size() != hostIds.size()) throw HostValidation.invalid();
        lockGroup(request.groupId());
        List<HostTypes.Host> locked = hosts.lock(hostIds);
        if (locked.size() != hostIds.size()) throw HostValidation.missing();
        // 必须完整验证整批资源范围后才开始写入，不能部分成功或泄露成功审计。
        access.requireHosts(hostIds);
        for (HostTypes.HostVersion host : request.hosts()) hosts.assignGroup(host, request.groupId());
        for (EntityId hostId : hostIds) changes.record(hostId,"host:group",hostId,java.util.Map.of());
    }

    /**
     * 仅在指定分组时锁定分组行，避免与分组删除交错。
     *
     * @param groupId 可选分组标识；null 表示不属于任何分组
     */
    private void lockGroup(EntityId groupId) {
        if (groupId != null) groups.lock(groupId);
    }

    /**
     * 显式授予创建者该主机访问权，并推进权限版本与记录授权审计。
     *
     * @param hostId 目标主机资产的唯一标识
     */
    private void grantCreator(EntityId hostId) {
        var principal = access.current();
        HostTypes.Grant grant = new HostTypes.Grant(new EntityId(ids.generate()), hostId, principal.userId(), null, principal.userId(), null);
        grants.insert(grant, principal.recoveryGeneration());
        grants.advancePermissions(grant);
        audit.event(actor(), "host:grant", hostId.toString(), "SUCCESS");
    }

    /**
     * 取得当前已认证用户标识，用于主机业务审计。
     *
     * @return 当前已认证请求用户 实体 ID 的文本形式
     */
    private String actor() { return access.current().userId().toString(); }
}
