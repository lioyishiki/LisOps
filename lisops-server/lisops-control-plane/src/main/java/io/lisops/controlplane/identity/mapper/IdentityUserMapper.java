package io.lisops.controlplane.identity.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.identity.entity.IdentityUserEntity;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 映射账户查询及条件更新，保留登录行锁、代际和版本推进规则。 */
@Mapper
public interface IdentityUserMapper extends BaseMapper<IdentityUserEntity> {
    /**
     * 查询未删除账户的认证权威。
     * @param userId 账户标识
     * @return 账户实体，未找到时为 null
     */
    IdentityUserEntity findActive(@Param("userId") EntityId userId);

    /**
     * 锁定登录目标，串行累计失败次数与账户锁定。
     * @param username 用户名
     * @return 已锁定账户，未找到时为 null
     */
    IdentityUserEntity lockForLogin(@Param("username") String username);

    /**
     * 按当前代际查询未删除账户。
     * @param generation 恢复代际
     * @return 按用户名和标识稳定排序的账户
     */
    List<IdentityUserEntity> findCurrent(@Param("generation") String generation);

    /**
     * 查询账户角色当前拥有的去重动作。
     * @param userId 账户标识
     * @return 实际授权动作
     */
    List<String> permissions(@Param("userId") EntityId userId);

    /**
     * 查询同代际内经直接或角色授权的有效主机。
     * @param userId 账户标识
     * @param generation 恢复代际
     * @return 去重主机标识
     */
    List<EntityId> visibleHosts(@Param("userId") EntityId userId, @Param("generation") String generation);

    /**
     * 在原账户快照计算的锁定期限下累计一次失败。
     * @param userId 账户标识
     * @param lockedUntil 锁定期限，未达阈值时为 null
     * @param now 服务端时间
     * @return 实际变更行数
     */
    int recordFailedLogin(@Param("userId") EntityId userId, @Param("lockedUntil") Instant lockedUntil, @Param("now") Instant now);

    /**
     * 清理失败次数和锁定期限。
     * @param userId 账户标识
     * @return 实际变更行数
     */
    int clearLoginFailures(@Param("userId") EntityId userId);

    /**
     * 串行化初始化和身份维护的跨账户不变量。
     * @return PostgreSQL 事务咨询锁的返回值
     */
    Object lockChanges();

    /**
     * 统计所有账户，包含历史代际和已删除账户。
     * @return 账户总数
     */
    long countAll();

    /**
     * 统计当前代际拥有身份管理权限的有效管理员。
     * @param generation 恢复代际
     * @return 去重管理员数
     */
    long countAdministrators(@Param("generation") String generation);

    /**
     * 更新启用状态与权限版本，仅在启用转禁用时推进认证版本。
     * @param userId 账户标识
     * @param enabled 目标启用状态
     * @return 实际变更行数
     */
    int updateEnabled(@Param("userId") EntityId userId, @Param("enabled") boolean enabled);

    /**
     * 重置摘要及锁定信息，推进认证与权限版本。
     * @param userId 账户标识
     * @param passwordHash 已派生摘要
     * @return 实际变更行数
     */
    int resetPassword(@Param("userId") EntityId userId, @Param("passwordHash") String passwordHash);

    /**
     * 逻辑删除账户并使现有认证和权限版本失效。
     * @param userId 账户标识
     * @return 实际变更行数
     */
    int softDelete(@Param("userId") EntityId userId);

    /**
     * 在角色动作改变后推进所有角色成员的权限版本。
     * @param roleId 角色标识
     * @return 实际变更行数
     */
    int advanceRoleMemberPermissions(@Param("roleId") EntityId roleId);
}
