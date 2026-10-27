package io.lisops.controlplane.hosts;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.audit.HostOperationChangeWriter;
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
     */
    public HostService(HostRepository hosts, HostGroupRepository groups, HostGrantRepository grants,
            SecurityAccess access, AuditWriter audit, HostOperationChangeWriter changes) {
        this.hosts = hosts;
        this.groups = groups;
        this.grants = grants;
        this.access = access;
        this.audit = audit;
        this.changes = changes;
    }

    /**
     * 核对主机读取动作，只对当前用户可见的主机分页。
     *
     * @param filter 包含分页、排序与分组、名称、注册状态的组合条件
     * @return 显式主机授权范围内的当前页资产及过滤总数
     */
    @Transactional(readOnly = true)
    public HostTypes.Page<HostTypes.Host> page(HostTypes.HostFilter filter) {
        access.requireAction("host:read");
        return hosts.page(filter, access.visibleHostIds());
    }

    /**
     * 读取主机存在性后验证资源授权，避免动作权限代替资源范围。
     *
     * @param hostId 目标主机资产的唯一标识
     * @return 未删除主机的公开资产资料、分组归属及当前版本
     */
    @Transactional(readOnly = true)
    public HostTypes.Host find(UUID hostId) {
        access.requireAction("host:read");
        HostTypes.Host host = hosts.find(hostId);
        access.requireHost(hostId);
        return host;
    }

    /**
     * 校验地址并锁定分组，创建资产、创建者授权与审计原子提交。
     *
     * @param request 需要创建的资产标识、地址、平台和可选分组
     * @return 未删除主机的公开资产资料、分组归属及当前版本
     * @throws io.lisops.foundation.http.ApiException 已有相同资产标识的有效主机
     */
    @Transactional
    public HostTypes.Host create(HostTypes.HostCreate request) {
        access.requireAction("host:write");
        HostValidation.address(request.address());
        lockGroup(request.groupId());
        UUID hostId = UUID.randomUUID();
        try { hosts.insert(hostId, request); }
        catch (DuplicateKeyException duplicate) { throw HostValidation.conflict(); }
        grantCreator(hostId);
        changes.record(hostId,"host:create",hostId,java.util.Map.of("hostId",hostId.toString()));
        return hosts.find(hostId);
    }

    /**
     * 核对资源权限、地址与分组后按版本写入，并将重复数据转换为冲突。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param request 需要替换的资产资料及调用方读取到的版本
     * @return 未删除主机的公开资产资料、分组归属及当前版本
     * @throws io.lisops.foundation.http.ApiException 修改后的资产标识与其他有效主机重复
     */
    @Transactional
    public HostTypes.Host update(UUID hostId, HostTypes.HostUpdate request) {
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
     * 验证动作和资源范围后按版本逻辑删除，成功审计与删除共享事务。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param version 调用方读取到的乐观锁版本，更新时必须仍然匹配
     */
    @Transactional
    public void delete(UUID hostId, long version) {
        access.requireAction("host:write");
        hosts.find(hostId);
        access.requireHost(hostId);
        hosts.delete(hostId, version);
        changes.record(hostId,"host:delete",hostId,java.util.Map.of("version",version+1));
    }

    /**
     * 先去重并锁定全部主机，完整验证范围后才写入，任一失败回滚整批。
     *
     * @param request 包含全部目标主机版本和目标分组的批量请求
     * @throws io.lisops.foundation.http.ApiException 批量主机标识重复，或请求中的主机不存在、已经删除
     */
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
        for (UUID hostId : hostIds) changes.record(hostId,"host:group",hostId,java.util.Map.of());
    }

    /**
     * 仅在指定分组时锁定分组行，避免与分组删除交错。
     *
     * @param groupId 可选分组标识；null 表示不属于任何分组
     */
    private void lockGroup(UUID groupId) {
        if (groupId != null) groups.lock(groupId);
    }

    /**
     * 显式授予创建者该主机访问权，并推进权限版本与记录授权审计。
     *
     * @param hostId 目标主机资产的唯一标识
     */
    private void grantCreator(UUID hostId) {
        var principal = access.current();
        HostTypes.Grant grant = new HostTypes.Grant(UUID.randomUUID(), hostId, principal.userId(), null, principal.userId(), null);
        grants.insert(grant, principal.recoveryGeneration());
        grants.advancePermissions(grant);
        audit.event(actor(), "host:grant", hostId.toString(), "SUCCESS");
    }

    /**
     * 取得当前已认证用户标识，用于主机业务审计。
     *
     * @return 当前已认证请求用户 UUID 的文本形式
     */
    private String actor() { return access.current().userId().toString(); }
}
