package io.lisops.controlplane.hosts;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.SecurityAccess;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 协调主机资产维护、分组锁定、创建者授权与事务审计。 */
@Service
public class HostService {
    private final HostRepository hosts;
    private final HostGroupRepository groups;
    private final HostGrantRepository grants;
    private final SecurityAccess access;
    private final AuditWriter audit;

    // 这些构造依赖用于把资产创建、分组锁定和创建者授权放在同一事务中；
    // 若资产创建拆为独立用例，再重新审视构造依赖数量。
    /** 注入资产、分组、授权和审计依赖，保证创建主机与创建者授权原子提交。 */
    public HostService(HostRepository hosts, HostGroupRepository groups, HostGrantRepository grants,
            SecurityAccess access, AuditWriter audit) {
        this.hosts = hosts;
        this.groups = groups;
        this.grants = grants;
        this.access = access;
        this.audit = audit;
    }

    /** 核对主机读取动作，只对当前用户可见的主机分页。 */
    @Transactional(readOnly = true)
    public HostTypes.Page<HostTypes.Host> page(HostTypes.HostFilter filter) {
        access.requireAction("host:read");
        return hosts.page(filter, access.visibleHostIds());
    }

    /** 读取主机存在性后验证资源授权，避免动作权限代替资源范围。 */
    @Transactional(readOnly = true)
    public HostTypes.Host find(UUID hostId) {
        access.requireAction("host:read");
        HostTypes.Host host = hosts.find(hostId);
        access.requireHost(hostId);
        return host;
    }

    /** 校验地址并锁定分组，创建资产、创建者授权与审计原子提交。 */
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

    /** 核对资源权限、地址与分组后按版本写入，并将重复数据转换为冲突。 */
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

    /** 验证动作和资源范围后按版本逻辑删除，成功审计与删除共享事务。 */
    @Transactional
    public void delete(UUID hostId, long version) {
        access.requireAction("host:write");
        hosts.find(hostId);
        access.requireHost(hostId);
        hosts.delete(hostId, version);
        audit.event(actor(), "host:delete", hostId.toString(), "SUCCESS");
    }

    /** 先去重并锁定全部主机，完整验证范围后才写入，任一失败回滚整批。 */
    @Transactional
    public void assignGroup(HostTypes.BatchGroup request) {
        access.requireAction("host:write");
        List<UUID> hostIds = request.hosts().stream().map(HostTypes.HostVersion::id).toList();
        if (new HashSet<>(hostIds).size() != hostIds.size()) throw HostValidation.invalid();
        lockGroup(request.groupId());
        List<HostTypes.Host> locked = hosts.lock(hostIds);
        if (locked.size() != hostIds.size()) throw HostValidation.missing();
        // 必须完整验证整批资源范围后才开始写入，不能部分成功或泄露成功审计。
        access.requireHosts(hostIds);
        for (HostTypes.HostVersion host : request.hosts()) hosts.assignGroup(host, request.groupId());
        for (UUID hostId : hostIds) audit.event(actor(), "host:group", hostId.toString(), "SUCCESS");
    }

    /** 仅在指定分组时锁定分组行，避免与分组删除交错。 */
    private void lockGroup(UUID groupId) {
        if (groupId != null) groups.lock(groupId);
    }

    /** 显式授予创建者该主机访问权，并推进权限版本与记录授权审计。 */
    private void grantCreator(UUID hostId) {
        var principal = access.current();
        HostTypes.Grant grant = new HostTypes.Grant(UUID.randomUUID(), hostId, principal.userId(), null, principal.userId(), null);
        grants.insert(grant, principal.recoveryGeneration());
        grants.advancePermissions(grant);
        audit.event(actor(), "host:grant", hostId.toString(), "SUCCESS");
    }

    /** 取得当前已认证用户标识，用于主机业务审计。 */
    private String actor() { return access.current().userId().toString(); }
}
