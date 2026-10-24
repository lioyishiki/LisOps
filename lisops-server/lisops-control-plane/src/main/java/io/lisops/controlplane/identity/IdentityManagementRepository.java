package io.lisops.controlplane.identity;

import io.lisops.foundation.http.ApiException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class IdentityManagementRepository {
    private final JdbcTemplate jdbc;
    public IdentityManagementRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public void lockChanges() { jdbc.queryForObject("SELECT pg_advisory_xact_lock(64473133003)", Object.class); }
    public List<IdentityDtos.UserView> users(String generation) {
        return jdbc.query("SELECT id,username,enabled,permission_version,created_at FROM iam_users WHERE recovery_generation=? AND deleted_at IS NULL ORDER BY username,id",
                (row, index) -> new IdentityDtos.UserView(row.getObject("id", UUID.class), row.getString("username"), row.getBoolean("enabled"),
                        userRoles(row.getObject("id", UUID.class)), row.getLong("permission_version"), row.getTimestamp("created_at").toInstant()), generation);
    }
    public IdentityDtos.UserView user(UUID userId, String generation) {
        return users(generation).stream().filter(user -> user.id().equals(userId)).findFirst().orElseThrow(IdentityManagementRepository::missing);
    }
    public Set<UUID> userRoles(UUID userId) { return new HashSet<>(jdbc.queryForList("SELECT role_id FROM iam_user_roles WHERE user_id=?", UUID.class, userId)); }
    public List<IdentityDtos.RoleView> roles() {
        return jdbc.query("SELECT id,code,name,builtin FROM iam_roles ORDER BY code,id", (row, index) -> {
            UUID id = row.getObject("id", UUID.class);
            return new IdentityDtos.RoleView(id, row.getString("code"), row.getString("name"), row.getBoolean("builtin"), actions(id));
        });
    }
    public IdentityDtos.RoleView role(UUID roleId) {
        return roles().stream().filter(role -> role.id().equals(roleId)).findFirst().orElseThrow(IdentityManagementRepository::missing);
    }
    public Set<String> actions(UUID roleId) { return new HashSet<>(jdbc.queryForList("SELECT action FROM iam_role_actions WHERE role_id=?", String.class, roleId)); }
    public void replaceUserRoles(UUID userId, Set<UUID> roleIds) {
        jdbc.update("DELETE FROM iam_user_roles WHERE user_id=?", userId);
        for (UUID roleId : roleIds) jdbc.update("INSERT INTO iam_user_roles(user_id,role_id) VALUES (?,?)", userId, roleId);
    }
    public void replaceActions(UUID roleId, Set<String> actions) {
        jdbc.update("DELETE FROM iam_role_actions WHERE role_id=?", roleId);
        for (String action : actions) jdbc.update("INSERT INTO iam_role_actions(role_id,action) VALUES (?,?)", roleId, action);
        jdbc.update("UPDATE iam_users SET permission_version=permission_version+1,updated_at=CURRENT_TIMESTAMP WHERE id IN (SELECT user_id FROM iam_user_roles WHERE role_id=?)", roleId);
    }
    public void requireAdministrator(String generation) {
        Long count = jdbc.queryForObject("""
                SELECT count(DISTINCT u.id) FROM iam_users u JOIN iam_user_roles ur ON ur.user_id=u.id
                JOIN iam_role_actions a ON a.role_id=ur.role_id
                WHERE u.enabled AND u.deleted_at IS NULL AND u.recovery_generation=? AND a.action='identity:manage'
                """, Long.class, generation);
        if (count == null || count == 0) throw conflict("必须保留至少一名有效管理员");
    }
    JdbcTemplate jdbc() { return jdbc; }
    public static ApiException missing() { return new ApiException("NOT_FOUND", "对象不存在", HttpStatus.NOT_FOUND); }
    public static ApiException conflict(String message) { return new ApiException("IDENTITY_CONFLICT", message, HttpStatus.CONFLICT); }
}
