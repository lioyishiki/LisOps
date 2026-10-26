package io.lisops.controlplane.hosts;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.SecurityAccess;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 将主机操作权限、资源范围和授权变更放入统一事务边界。 */
@Service
public class HostGrantService {
    private final HostRepository hosts;
    private final HostGrantRepository grants;
    private final SecurityAccess access;
    private final AuditWriter audit;

    /** 注入主机锁、授权存储、访问校验和事务审计依赖。 */
    public HostGrantService(HostRepository hosts, HostGrantRepository grants, SecurityAccess access, AuditWriter audit) {
        this.hosts = hosts;
        this.grants = grants;
        this.access = access;
        this.audit = audit;
    }

    /** 验证主机授权管理动作及资源范围后读取当前代际授权。 */
    @Transactional(readOnly = true)
    public List<HostTypes.Grant> list(UUID hostId) {
        authorizedHost(hostId);
        return grants.list(hostId, access.current().recoveryGeneration());
    }

    /** 锁定主机后创建授权，推进权限版本并在同一事务写入审计。 */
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

    /** 锁定主机并核对授权归属，撤销授权和权限版本变更原子提交。 */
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

    /** 在读取授权前同时核对动作权限、主机存在性和资源范围。 */
    private void authorizedHost(UUID hostId) {
        access.requireAction("host:grant");
        hosts.find(hostId);
        access.requireHost(hostId);
    }

    /** 先锁定有效主机再核对资源范围，防止与删除或授权变更并发穿透。 */
    private void authorizedMutation(UUID hostId) {
        access.requireAction("host:grant");
        if (hosts.lock(List.of(hostId)).isEmpty()) throw HostValidation.missing();
        access.requireHost(hostId);
    }
}
