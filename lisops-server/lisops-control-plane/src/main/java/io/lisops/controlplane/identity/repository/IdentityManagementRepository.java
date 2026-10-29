package io.lisops.controlplane.identity.repository;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.identity.dto.IdentityDtos;
import io.lisops.controlplane.identity.entity.IdentityRoleEntity;
import io.lisops.controlplane.identity.entity.IdentityUserEntity;
import io.lisops.controlplane.identity.mapper.IdentityRoleMapper;
import io.lisops.controlplane.identity.mapper.IdentityUserMapper;
import io.lisops.foundation.http.ApiException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;

/** 持久化账户角色关系，保护至少一名有效管理员的系统约束。 */
@Repository
public class IdentityManagementRepository {
    private final IdentityUserMapper users;
    private final IdentityRoleMapper roles;
    /**
     * 注入与身份维护事务共享的账户和角色映射。
     *
     * @param users 账户持久化映射
     * @param roles 角色及关系持久化映射
     */
    public IdentityManagementRepository(IdentityUserMapper users, IdentityRoleMapper roles) { this.users = users; this.roles = roles; }
    /** 以事务级全局锁串行化身份维护，保护最后管理员等跨行约束。 */
    public void lockChanges() { users.lockChanges(); }

    /**
     * 在引用检查前锁定角色，阻止主机授权在检查与删除之间新增引用。
     * @param roleId 待删除角色
     * @throws ApiException 角色不存在
     */
    public void lockRole(EntityId roleId) {
        if (roles.lockExisting(roleId) == null) throw missing();
    }
    /**
     * 读取当前恢复代际且未删除的用户公开视图。
     *
     * @param generation 目标身份或证明绑定的恢复代际
     * @return 当前恢复代际未删除用户的公开视图列表；没有用户时为空列表
     */
    public List<IdentityDtos.UserView> users(String generation) {
        return users.findCurrent(generation).stream().map(user -> new IdentityDtos.UserView(user.id(), user.username(),
                user.enabled(), userRoles(user.id()), user.permissionVersion(), user.createdAt())).toList();
    }
    /**
     * 从当前代际用户视图中查找账户，避免操作恢复前的旧身份。
     *
     * @param userId 目标用户的唯一标识
     * @param generation 目标身份或证明绑定的恢复代际
     * @return 不含密码摘要的用户状态、角色关系与权限版本视图
     */
    public IdentityDtos.UserView user(EntityId userId, String generation) {
        return users(generation).stream().filter(user -> user.id().equals(userId)).findFirst().orElseThrow(IdentityManagementRepository::missing);
    }
    /**
     * 读取用户当前被分配的角色标识集合。
     *
     * @param userId 目标用户的唯一标识
     * @return 该账户或证明范围实际持有的去重角色标识集合；没有角色时为空集合
     */
    public Set<EntityId> userRoles(EntityId userId) { return new HashSet<>(roles.userRoles(userId)); }
    /**
     * 读取角色元数据和实时动作集合。
     *
     * @return 按编码稳定排序的角色和动作列表；没有角色时为空列表
     */
    public List<IdentityDtos.RoleView> roles() {
        return roles.findAll().stream().map(role -> new IdentityDtos.RoleView(role.id(), role.code(), role.name(),
                role.builtin(), actions(role.id()))).toList();
    }
    /**
     * 读取指定角色，缺失时返回统一未找到错误。
     *
     * @param roleId 目标角色的唯一标识
     * @return 指定角色的编码、名称及当前完整动作权限视图
     */
    public IdentityDtos.RoleView role(EntityId roleId) {
        return roles().stream().filter(role -> role.id().equals(roleId)).findFirst().orElseThrow(IdentityManagementRepository::missing);
    }
    /**
     * 读取指定角色当前拥有的动作权限。
     *
     * @param roleId 目标角色的唯一标识
     * @return 数据库当前角色关系中去重的动作权限集合；没有动作时为空集合
     */
    public Set<String> actions(EntityId roleId) { return new HashSet<>(roles.actions(roleId)); }
    /**
     * 完整替换用户角色关系，由调用方事务保证删除和新增原子性。
     *
     * @param userId 目标用户的唯一标识
     * @param roleIds 用户应持有的完整角色标识集合
     */
    public void replaceUserRoles(EntityId userId, Set<EntityId> roleIds) {
        roles.removeUserRoles(userId);
        for (EntityId roleId : roleIds) roles.assignUserRole(userId, roleId);
    }
    /**
     * 替换角色动作集合，并推进所有角色成员的权限版本。
     *
     * @param roleId 目标角色的唯一标识
     * @param actions 角色应持有的完整动作权限集合
     */
    public void replaceActions(EntityId roleId, Set<String> actions) {
        roles.removeActions(roleId);
        for (String action : actions) roles.assignAction(roleId, action);
        users.advanceRoleMemberPermissions(roleId);
    }
    /**
     * 要求当前代际至少保留一名启用且拥有身份管理动作的有效账户。
     *
     * @param generation 目标身份或证明绑定的恢复代际
     * @throws ApiException 操作将使系统不再具有可用的管理员账户
     */
    public void requireAdministrator(String generation) {
        if (users.countAdministrators(generation) == 0) throw conflict("必须保留至少一名有效管理员");
    }
    /**
     * 判断用户表是否从未建立过账户，历史或删除账户同样阻止重复初始化。
     * @return 允许首次初始化时为 true
     */
    public boolean requiresInitialization() { return users.countAll() == 0; }

    /**
     * 为初始化账户分配现有内置管理员角色。
     * @param userId 首次管理员账户
     */
    public void assignAdministrator(EntityId userId) { roles.assignAdministrator(userId); }

    /**
     * 返回身份对象不存在的统一错误。
     *
     * @return 错误码为 {@code NOT_FOUND} 的业务异常对象，由调用方决定何时抛出
     */
    public static ApiException missing() { return new ApiException("NOT_FOUND", "对象不存在", HttpStatus.NOT_FOUND); }
    /**
     * 返回带明确业务原因的身份维护冲突。
     *
     * @param message 需要向调用者说明的固定业务冲突原因
     * @return 错误码为 {@code IDENTITY_CONFLICT} 的业务异常对象，由调用方决定何时抛出
     */
    public static ApiException conflict(String message) { return new ApiException("IDENTITY_CONFLICT", message, HttpStatus.CONFLICT); }

    /**
     * 保存已验证账户及派生摘要，不接触密码明文。
     * @param id 新账户标识
     * @param username 已验证用户名
     * @param passwordHash 已派生密码摘要
     * @param generation 当前恢复代际
     */
    public void insertUser(EntityId id, String username, String passwordHash, String generation) {
        users.insert(new IdentityUserEntity(id, username, passwordHash, null, null, null, generation,
                null, null, null, null, null));
    }

    /**
     * 按原状态更新启用与权限版本，禁用时推进认证版本。
     * @param userId 目标账户
     * @param enabled 目标启用状态
     */
    public void updateUser(EntityId userId, boolean enabled) {
        users.updateEnabled(userId, enabled);
    }

    /**
     * 替换已派生摘要并推进原认证和权限版本。
     * @param userId 目标账户
     * @param passwordHash 已派生密码摘要
     */
    public void resetPassword(EntityId userId, String passwordHash) {
        users.resetPassword(userId, passwordHash);
    }

    /**
     * 按原逻辑删除账户并使现有会话版本失效。
     * @param userId 目标账户
     */
    public void deleteUser(EntityId userId) {
        users.softDelete(userId);
    }

    /**
     * 保存角色编码与名称，关系写入仍由调用方协调。
     * @param id 新角色标识
     * @param code 角色编码
     * @param name 角色名称
     */
    public void insertRole(EntityId id, String code, String name) {
        roles.insert(new IdentityRoleEntity(id, code, name, null, null, null));
    }

    /**
     * 更新角色名称，动作替换与审计仍属于调用方事务。
     * @param roleId 目标角色
     * @param name 目标名称
     */
    public void renameRole(EntityId roleId, String name) {
        roles.rename(roleId, name);
    }

    /**
     * 读取账户角色与主机授权引用总数，保留原可空数据库结果。
     * @param roleId 目标角色
     * @return 原 SQL 返回的引用总数；数据库返回空值时为 null
     */
    public Long roleAssignments(EntityId roleId) {
        return roles.assignments(roleId);
    }

    /**
     * 显式清理角色动作再删除已通过引用检查的角色，由调用方事务保证原子性。
     * @param roleId 目标角色
     */
    public void deleteRole(EntityId roleId) {
        roles.removeActions(roleId);
        roles.deleteById(roleId);
    }
}
