package io.lisops.controlplane.hosts.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.hosts.entity.HostGrantEntity;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 映射当前恢复代际的主机授权及授权变更触发的权限版本推进。 */
@Mapper
public interface HostGrantMapper extends BaseMapper<HostGrantEntity> {
    /**
     * 按创建时间与主键读取当前代际授权。
     *
     * @param hostId 主机标识
     * @param generation 当前恢复代际
     * @return 属于该代际的授权列表
     */
    List<HostGrantEntity> listCurrent(@Param("hostId") EntityId hostId, @Param("generation") String generation);

    /**
     * 仅删除当前代际内的指定授权。
     *
     * @param grantId 授权标识
     * @param generation 当前恢复代际
     * @return 实际删除行数
     */
    int deleteCurrent(@Param("grantId") EntityId grantId, @Param("generation") String generation);

    /**
     * 锁定当前代际已启用且未删除的用户，避免授权与账户状态变更交错。
     *
     * @param userId 用户标识
     * @param generation 当前恢复代际
     * @return 已锁定用户标识；目标不可用时为 null
     */
    EntityId lockEnabledUser(@Param("userId") EntityId userId, @Param("generation") String generation);

    /**
     * 共享锁定角色父行，避免授权与角色删除交错。
     *
     * @param roleId 角色标识
     * @return 已锁定角色标识；目标不存在时为 null
     */
    EntityId lockRole(@Param("roleId") EntityId roleId);

    /**
     * 推进直接获授权用户的权限版本。
     *
     * @param userId 用户标识
     * @return 实际更新行数
     */
    int advanceUserPermissions(@Param("userId") EntityId userId);

    /**
     * 推进当前角色全部成员的权限版本。
     *
     * @param roleId 角色标识
     * @return 实际更新行数
     */
    int advanceRolePermissions(@Param("roleId") EntityId roleId);
}
