package io.lisops.controlplane.identity.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.identity.entity.IdentityRoleEntity;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 映射角色元数据和身份关系，替换集合的事务仍由业务服务协调。 */
@Mapper
public interface IdentityRoleMapper extends BaseMapper<IdentityRoleEntity> {
    /**
     * 查询角色目录。
     * @return 按编码和标识稳定排序的角色
     */
    List<IdentityRoleEntity> findAll();

    /**
     * 锁定角色父行，使删除检查与并发主机授权串行。
     * @param roleId 角色标识
     * @return 已锁定角色标识；角色不存在时为 null
     */
    EntityId lockExisting(@Param("roleId") EntityId roleId);

    /**
     * 查询用户持有的角色。
     * @param userId 用户标识
     * @return 角色标识列表
     */
    List<EntityId> userRoles(@Param("userId") EntityId userId);

    /**
     * 查询角色持有的动作。
     * @param roleId 角色标识
     * @return 动作列表
     */
    List<String> actions(@Param("roleId") EntityId roleId);

    /**
     * 删除用户全部角色关系。
     * @param userId 用户标识
     * @return 实际删除数
     */
    int removeUserRoles(@Param("userId") EntityId userId);

    /**
     * 新增一条用户角色关系。
     * @param userId 用户标识
     * @param roleId 角色标识
     * @return 实际新增数
     */
    int assignUserRole(@Param("userId") EntityId userId, @Param("roleId") EntityId roleId);

    /**
     * 为首次管理员分配内置 ADMIN 角色。
     * @param userId 新用户标识
     * @return 实际新增关系数
     */
    int assignAdministrator(@Param("userId") EntityId userId);

    /**
     * 删除角色全部动作关系。
     * @param roleId 角色标识
     * @return 实际删除数
     */
    int removeActions(@Param("roleId") EntityId roleId);

    /**
     * 新增一条角色动作关系。
     * @param roleId 角色标识
     * @param action 已验证动作
     * @return 实际新增数
     */
    int assignAction(@Param("roleId") EntityId roleId, @Param("action") String action);

    /**
     * 修改角色名称并更新数据库时间。
     * @param roleId 角色标识
     * @param name 目标名称
     * @return 实际变更行数
     */
    int rename(@Param("roleId") EntityId roleId, @Param("name") String name);

    /**
     * 统计用户关系与主机授权对角色的引用。
     * @param roleId 角色标识
     * @return 引用总数
     */
    Long assignments(@Param("roleId") EntityId roleId);
}
