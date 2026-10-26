package io.lisops.controlplane.identity;

import io.lisops.foundation.http.ApiException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 持久化账户角色关系，保护至少一名有效管理员的系统约束。 */
@Repository
public class IdentityManagementRepository {
    private final JdbcTemplate jdbc;
    /**
     * 注入身份维护使用的 JDBC 事务入口。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     */
    public IdentityManagementRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    /** 以事务级全局锁串行化身份维护，保护最后管理员等跨行约束。 */
    public void lockChanges() { jdbc.queryForObject("SELECT pg_advisory_xact_lock(64473133003)", Object.class); }
    /**
     * 读取当前恢复代际且未删除的用户公开视图。
     *
     * @param generation 目标身份或证明绑定的恢复代际
     * @return 当前恢复代际未删除用户的公开视图列表；没有用户时为空列表
     */
    public List<IdentityDtos.UserView> users(String generation) {
        return jdbc.query("SELECT id,username,enabled,permission_version,created_at FROM iam_users WHERE recovery_generation=? AND deleted_at IS NULL ORDER BY username,id",
                (row, index) -> new IdentityDtos.UserView(row.getObject("id", UUID.class), row.getString("username"), row.getBoolean("enabled"),
                        userRoles(row.getObject("id", UUID.class)), row.getLong("permission_version"), row.getTimestamp("created_at").toInstant()), generation);
    }
    /**
     * 从当前代际用户视图中查找账户，避免操作恢复前的旧身份。
     *
     * @param userId 目标用户的唯一标识
     * @param generation 目标身份或证明绑定的恢复代际
     * @return 不含密码摘要的用户状态、角色关系与权限版本视图
     */
    public IdentityDtos.UserView user(UUID userId, String generation) {
        return users(generation).stream().filter(user -> user.id().equals(userId)).findFirst().orElseThrow(IdentityManagementRepository::missing);
    }
    /**
     * 读取用户当前被分配的角色标识集合。
     *
     * @param userId 目标用户的唯一标识
     * @return 该账户或证明范围实际持有的去重角色标识集合；没有角色时为空集合
     */
    public Set<UUID> userRoles(UUID userId) { return new HashSet<>(jdbc.queryForList("SELECT role_id FROM iam_user_roles WHERE user_id=?", UUID.class, userId)); }
    /**
     * 读取角色元数据和实时动作集合。
     *
     * @return 按编码稳定排序的角色和动作列表；没有角色时为空列表
     */
    public List<IdentityDtos.RoleView> roles() {
        return jdbc.query("SELECT id,code,name,builtin FROM iam_roles ORDER BY code,id", (row, index) -> {
            UUID id = row.getObject("id", UUID.class);
            return new IdentityDtos.RoleView(id, row.getString("code"), row.getString("name"), row.getBoolean("builtin"), actions(id));
        });
    }
    /**
     * 读取指定角色，缺失时返回统一未找到错误。
     *
     * @param roleId 目标角色的唯一标识
     * @return 指定角色的编码、名称及当前完整动作权限视图
     */
    public IdentityDtos.RoleView role(UUID roleId) {
        return roles().stream().filter(role -> role.id().equals(roleId)).findFirst().orElseThrow(IdentityManagementRepository::missing);
    }
    /**
     * 读取指定角色当前拥有的动作权限。
     *
     * @param roleId 目标角色的唯一标识
     * @return 数据库当前角色关系中去重的动作权限集合；没有动作时为空集合
     */
    public Set<String> actions(UUID roleId) { return new HashSet<>(jdbc.queryForList("SELECT action FROM iam_role_actions WHERE role_id=?", String.class, roleId)); }
    /**
     * 完整替换用户角色关系，由调用方事务保证删除和新增原子性。
     *
     * @param userId 目标用户的唯一标识
     * @param roleIds 用户应持有的完整角色标识集合
     */
    public void replaceUserRoles(UUID userId, Set<UUID> roleIds) {
        jdbc.update("DELETE FROM iam_user_roles WHERE user_id=?", userId);
        for (UUID roleId : roleIds) jdbc.update("INSERT INTO iam_user_roles(user_id,role_id) VALUES (?,?)", userId, roleId);
    }
    /**
     * 替换角色动作集合，并推进所有角色成员的权限版本。
     *
     * @param roleId 目标角色的唯一标识
     * @param actions 角色应持有的完整动作权限集合
     */
    public void replaceActions(UUID roleId, Set<String> actions) {
        jdbc.update("DELETE FROM iam_role_actions WHERE role_id=?", roleId);
        for (String action : actions) jdbc.update("INSERT INTO iam_role_actions(role_id,action) VALUES (?,?)", roleId, action);
        jdbc.update("UPDATE iam_users SET permission_version=permission_version+1,updated_at=CURRENT_TIMESTAMP WHERE id IN (SELECT user_id FROM iam_user_roles WHERE role_id=?)", roleId);
    }
    /**
     * 要求当前代际至少保留一名启用且拥有身份管理动作的有效账户。
     *
     * @param generation 目标身份或证明绑定的恢复代际
     * @throws ApiException 操作将使系统不再具有可用的管理员账户
     */
    public void requireAdministrator(String generation) {
        Long count = jdbc.queryForObject("""
                SELECT count(DISTINCT u.id) FROM iam_users u JOIN iam_user_roles ur ON ur.user_id=u.id
                JOIN iam_role_actions a ON a.role_id=ur.role_id
                WHERE u.enabled AND u.deleted_at IS NULL AND u.recovery_generation=? AND a.action='identity:manage'
                """, Long.class, generation);
        if (count == null || count == 0) throw conflict("必须保留至少一名有效管理员");
    }
    /**
     * 向同包业务事务提供已注入的 JDBC 访问入口。
     *
     * @return 与当前身份维护事务共用的 JDBC 访问入口
     */
    JdbcTemplate jdbc() { return jdbc; }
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
}
