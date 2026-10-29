package io.lisops.controlplane.hosts.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.repository.HostGrantRepository;
import io.lisops.controlplane.hosts.repository.HostRepository;
import io.lisops.controlplane.hosts.service.HostGrantService;
import io.lisops.controlplane.hosts.validation.HostValidation;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 将主机操作权限、资源范围和授权变更放入统一事务边界。 */
@Service("hostGrantService")
public class HostGrantServiceImpl implements HostGrantService {
    private final SnowflakeIds ids;
    private final HostRepository hosts;
    private final HostGrantRepository grants;
    private final SecurityAccess access;
    private final AuditWriter audit;

    /**
     * 注入主机锁、授权存储、访问校验和事务审计依赖。
     *
     * @param hosts 用于资产查询和稳定行锁的主机仓储
     * @param grants 持久化显式主机授权并推进权限版本的仓储
     * @param access 逐请求读取权威状态的动作与主机资源授权组件
     * @param audit 写入固定标识符事件的事务审计服务
     * @param ids 使用共享数据库租约的雪花实体发号组件
     */
    public HostGrantServiceImpl(HostRepository hosts, HostGrantRepository grants, SecurityAccess access, AuditWriter audit, SnowflakeIds ids) {
        this.ids = ids;
        this.hosts = hosts;
        this.grants = grants;
        this.access = access;
        this.audit = audit;
    }

    /**
     * 校验当前主机访问范围后，只列出本恢复世代的显式授权。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional(readOnly = true)
    public List<HostTypes.Grant> list(EntityId hostId) {
        authorizedHost(hostId);
        return grants.list(hostId, access.current().recoveryGeneration());
    }

    /**
     * 在同一事务内锁定并校验授权目标、创建授权、推进权限版本并记录审计。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional
    public HostTypes.Grant create(EntityId hostId, HostTypes.GrantCreate request) {
        authorizedMutation(hostId);
        var principal = access.current();
        grants.validateTarget(request, principal.recoveryGeneration());
        EntityId grantId = new EntityId(ids.generate());
        HostTypes.Grant grant = new HostTypes.Grant(grantId, hostId, request.userId(), request.roleId(), principal.userId(), null);
        try { grants.insert(grant, principal.recoveryGeneration()); }
        catch (DuplicateKeyException duplicate) { throw HostValidation.conflict(); }
        grants.advancePermissions(grant);
        audit.event(principal.userId().toString(), "host:grant", hostId + "/" + grantId, "SUCCESS");
        return grants.list(hostId, principal.recoveryGeneration()).stream()
                .filter(created -> created.id().equals(grantId)).findFirst().orElseThrow(HostValidation::missing);
    }

    /**
     * 校验目标授权归属后原子撤销授权并推进权限版本，使既有会话及时失效。
     *
     * {@inheritDoc}
     */
    @Override
    @Transactional
    public void delete(EntityId hostId, EntityId grantId) {
        authorizedMutation(hostId);
        var principal = access.current();
        HostTypes.Grant grant = grants.list(hostId, principal.recoveryGeneration()).stream()
                .filter(existing -> existing.id().equals(grantId)).findFirst().orElseThrow(HostValidation::missing);
        grants.delete(grantId, principal.recoveryGeneration());
        grants.advancePermissions(grant);
        audit.event(principal.userId().toString(), "host:revoke", hostId + "/" + grantId, "SUCCESS");
    }

    /**
     * 在读取授权前同时核对动作权限、主机存在性和资源范围。
     *
     * @param hostId 目标主机资产的唯一标识
     */
    private void authorizedHost(EntityId hostId) {
        access.requireAction("host:grant");
        hosts.find(hostId);
        access.requireHost(hostId);
    }

    /**
     * 先锁定有效主机再核对资源范围，防止与删除或授权变更并发穿透。
     *
     * @param hostId 目标主机资产的唯一标识
     * @throws io.lisops.foundation.http.ApiException 主机已删除、授权已变化或操作者当前权限不允许修改
     */
    private void authorizedMutation(EntityId hostId) {
        access.requireAction("host:grant");
        if (hosts.lock(List.of(hostId)).isEmpty()) throw HostValidation.missing();
        access.requireHost(hostId);
    }
}
