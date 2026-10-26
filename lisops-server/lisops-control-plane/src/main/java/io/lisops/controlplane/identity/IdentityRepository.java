package io.lisops.controlplane.identity;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import io.lisops.foundation.security.BrowserSessions;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 读取登录与授权所需的数据库权威状态，持久化会话和失败锁定信息。 */
@Repository
public class IdentityRepository {
    private final JdbcTemplate jdbc;
    /** 注入数据库访问入口，所有认证与权限查询都读取该持久化权威。 */
    public IdentityRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    /** 承载认证使用的内部账户状态，文本输出不包含密码摘要。 */
    public record Account(UUID id, String username, String passwordHash, boolean enabled, long permissionVersion,
                          long authenticationVersion, String generation, int failures, Instant lockedUntil) {
        /** 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。 */
        @Override public String toString() { return "Account[id=" + id + ", credentials=REDACTED]"; }
    }

    /** 按用户标识读取未删除账户的认证权威状态。 */
    public Account account(UUID id) {
        return first(jdbc.query("SELECT * FROM iam_users WHERE id=? AND deleted_at IS NULL", IdentityRepository::account, id));
    }
    /** 锁定登录账户行，使失败计数和锁定判断在并发登录下保持一致。 */
    public Account accountForLogin(String username) {
        return first(jdbc.query("SELECT * FROM iam_users WHERE username=? AND deleted_at IS NULL FOR UPDATE", IdentityRepository::account, username));
    }
    /** 从当前用户角色关系实时汇总去重的动作权限。 */
    public Set<String> permissions(UUID userId) {
        return new HashSet<>(jdbc.queryForList("""
                SELECT DISTINCT a.action FROM iam_user_roles ur JOIN iam_role_actions a ON a.role_id=ur.role_id
                WHERE ur.user_id=?
                """, String.class, userId));
    }
    /** 仅返回当前恢复代际中直接或经角色显式授权的有效主机。 */
    public Set<UUID> visibleHosts(UUID userId, String generation) {
        return new HashSet<>(jdbc.queryForList("""
                SELECT DISTINCT g.host_id FROM host_grants g JOIN hosts h ON h.id=g.host_id AND h.deleted_at IS NULL
                WHERE g.recovery_generation=? AND (g.user_id=? OR g.role_id IN
                    (SELECT role_id FROM iam_user_roles WHERE user_id=?))
                """, UUID.class, generation, userId, userId));
    }
    /** 核对数据库会话归属、代际、认证版本和有效期，不单凭 Redis 令牌放行。 */
    public boolean sessionActive(BrowserSessions.Subject subject, Instant now) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM iam_sessions WHERE session_id=? AND user_id=? AND recovery_generation=?
                    AND authentication_version=? AND revoked_at IS NULL AND expires_at>?
                """, Long.class, UUID.fromString(subject.sessionId()), subject.userId(), subject.generation(),
                subject.authenticationVersion(), java.sql.Timestamp.from(now));
        return Long.valueOf(1).equals(count);
    }
    /** 将新会话登记为数据库权威，使用服务端时间设置八小时有效期。 */
    public void createSession(BrowserSessions.Issued issued, Account account, Instant now) {
        jdbc.update("""
                INSERT INTO iam_sessions(session_id,user_id,recovery_generation,authentication_version,created_at,expires_at)
                VALUES (?,?,?,?,?,?)
                """, issued.sessionId(), account.id(), account.generation(), account.authenticationVersion(),
                java.sql.Timestamp.from(now), java.sql.Timestamp.from(now.plusSeconds(28800)));
    }
    /** 累计失败次数，第五次及之后设置十五分钟账户锁定。 */
    public void failedLogin(Account account, Instant now) {
        Instant unlock = account.failures() + 1 >= 5 ? now.plusSeconds(900) : null;
        jdbc.update("UPDATE iam_users SET login_failures=login_failures+1,locked_until=?,updated_at=? WHERE id=?",
                unlock == null ? null : java.sql.Timestamp.from(unlock), java.sql.Timestamp.from(now), account.id());
    }
    /** 清空账户失败计数和锁定时间。 */
    public void clearLoginFailures(UUID userId) {
        jdbc.update("UPDATE iam_users SET login_failures=0,locked_until=NULL WHERE id=?", userId);
    }
    /** 在锁定已过期后清空累计失败状态，开始新的尝试周期。 */
    public void resetExpiredLock(UUID userId) { clearLoginFailures(userId); }
    /** 将空查询映射为空账户，供统一认证失败流程隐藏账户存在性。 */
    private static Account first(List<Account> accounts) { return accounts.isEmpty() ? null : accounts.getFirst(); }
    /** 将数据库行映射为包含认证版本、恢复代际与锁定状态的内部账户快照。 */
    private static Account account(ResultSet row, int index) throws SQLException {
        var lockedUntil = row.getTimestamp("locked_until");
        return new Account(row.getObject("id", UUID.class), row.getString("username"), row.getString("password_hash"),
                row.getBoolean("enabled"), row.getLong("permission_version"), row.getLong("authentication_version"),
                row.getString("recovery_generation"), row.getInt("login_failures"), lockedUntil == null ? null : lockedUntil.toInstant());
    }
}
