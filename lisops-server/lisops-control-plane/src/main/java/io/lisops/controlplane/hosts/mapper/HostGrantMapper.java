package io.lisops.controlplane.hosts.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.lisops.controlplane.hosts.entity.HostGrantEntity;
import java.util.List;
import java.util.UUID;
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
    List<HostGrantEntity> listCurrent(@Param("hostId") UUID hostId, @Param("generation") String generation);

    /**
     * 仅删除当前代际内的指定授权。
     *
     * @param grantId 授权标识
     * @param generation 当前恢复代际
     * @return 实际删除行数
     */
    int deleteCurrent(@Param("grantId") UUID grantId, @Param("generation") String generation);

    /**
     * 检查用户在当前代际已启用，保持既有授权目标合同。
     *
     * @param userId 用户标识
     * @param generation 当前恢复代际
     * @return 满足条件的用户数
     */
    long countEnabledUser(@Param("userId") UUID userId, @Param("generation") String generation);

    /**
     * 检查角色是否存在。
     *
     * @param roleId 角色标识
     * @return 满足条件的角色数
     */
    long countRole(@Param("roleId") UUID roleId);

    /**
     * 推进直接获授权用户的权限版本。
     *
     * @param userId 用户标识
     * @return 实际更新行数
     */
    int advanceUserPermissions(@Param("userId") UUID userId);

    /**
     * 推进当前角色全部成员的权限版本。
     *
     * @param roleId 角色标识
     * @return 实际更新行数
     */
    int advanceRolePermissions(@Param("roleId") UUID roleId);
}
