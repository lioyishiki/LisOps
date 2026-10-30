package io.lisops.controlplane.hosts.repository;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.entity.HostGrantEntity;
import io.lisops.controlplane.hosts.mapper.HostGrantMapper;
import io.lisops.controlplane.hosts.validation.HostValidation;
import java.util.List;
import org.springframework.stereotype.Repository;

/** 持久化当前恢复代际的主机授权，并推进受影响账户的权限版本。 */
@Repository
public class HostGrantRepository {
    private final HostGrantMapper mapper;

    /**
     * 注入参与当前业务事务的授权映射入口。
     *
     * @param mapper 主机授权持久化 Mapper
     */
    HostGrantRepository(HostGrantMapper mapper) { this.mapper = mapper; }

    /**
     * 按主机与恢复代际读取授权，避免恢复前的授权重新生效。
     *
     * @param hostId 主机标识
     * @param generation 当前恢复代际
     * @return 按创建时间与主键排序的授权列表
     */
    public List<HostTypes.Grant> list(EntityId hostId, String generation) {
        return mapper.listCurrent(hostId, generation).stream().map(HostGrantRepository::view).toList();
    }

    /**
     * 复用 MyBatis-Plus 保存授权及创建主体，创建时刻使用数据库默认值。
     *
     * @param grant 新授权的目标与创建主体
     * @param generation 当前恢复代际
     */
    public void insert(HostTypes.Grant grant, String generation) {
        mapper.insert(new HostGrantEntity(grant.id(), grant.hostId(), grant.userId(), grant.roleId(), generation, grant.createdBy(), null));
    }

    /**
     * 按标识与恢复代际删除授权，未命中时返回未找到。
     *
     * @param grantId 授权标识
     * @param generation 当前恢复代际
     * @throws io.lisops.foundation.http.ApiException 授权不存在或不属于当前代际
     */
    public void delete(EntityId grantId, String generation) {
        if (mapper.deleteCurrent(grantId, generation) != 1) throw HostValidation.missing();
    }

    /**
     * 要求用户与角色二选一，并在当前事务锁定可用父行直到授权提交。
     *
     * @param request 用户与角色二选一的授权目标
     * @param generation 当前恢复代际
     * @throws io.lisops.foundation.http.ApiException 目标类型无效或目标不存在
     */
    public void validateTarget(HostTypes.GrantCreate request, String generation) {
        if ((request.userId() == null) == (request.roleId() == null)) throw HostValidation.invalid();
        EntityId target = request.userId() != null
                ? mapper.lockEnabledUser(request.userId(), generation) : mapper.lockRole(request.roleId());
        if (target == null) throw HostValidation.missing();
    }

    /**
     * 推进直接获授权用户或角色成员的权限版本。
     *
     * @param grant 本次变更的主机授权
     */
    public void advancePermissions(HostTypes.Grant grant) {
        if (grant.userId() != null) mapper.advanceUserPermissions(grant.userId());
        else mapper.advanceRolePermissions(grant.roleId());
    }

    /**
     * 将持久化授权投影为不暴露恢复代际的公开资料。
     *
     * @param grant 当前代际的数据库授权记录
     * @return 公开主机授权视图
     */
    private static HostTypes.Grant view(HostGrantEntity grant) {
        return new HostTypes.Grant(grant.id(), grant.hostId(), grant.userId(), grant.roleId(), grant.createdBy(), grant.createdAt());
    }
}
