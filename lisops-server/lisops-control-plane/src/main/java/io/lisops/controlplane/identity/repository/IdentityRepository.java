package io.lisops.controlplane.identity.repository;

import io.lisops.foundation.security.BrowserSessions;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 读取登录与授权所需的数据库权威状态，持久化会话和失败锁定信息。 */
@Repository
public class IdentityRepository {
    private final JdbcTemplate jdbc;
    /**
     * 注入数据库访问入口，所有认证与权限查询都读取该持久化权威。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     */
    public IdentityRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    /**
     * 承载认证使用的内部账户状态，文本输出不包含密码摘要。
     *
     * @param id 目标用户的唯一标识
     * @param username 符合平台账户编码约束的用户名
     * @param passwordHash 内部账户使用的密码摘要，不得进入公开响应
     * @param enabled 账户是否启用
     * @param permissionVersion 账户权限版本，授权变化时递增
     * @param authenticationVersion 账户当前认证版本，推进后旧会话失效
     * @param generation 目标身份或证明绑定的恢复代际
     * @param failures 账户已累计的失败登录次数
     * @param lockedUntil 账户锁定截止时刻；未锁定时为 null
     */
    public record Account(UUID id, String username, String passwordHash, boolean enabled, long permissionVersion,
                          long authenticationVersion, String generation, int failures, Instant lockedUntil) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "Account[id=" + id + ", credentials=REDACTED]"; }
    }

    /**
     * 按用户标识读取未删除账户的认证权威状态。
     *
     * @param id 目标用户的唯一标识
     * @return 指定未删除账户的内部快照；按标识查询未命中时为 null
     */
    public Account account(UUID id) {
        return first(jdbc.query("SELECT * FROM iam_users WHERE id=? AND deleted_at IS NULL", IdentityRepository::account, id));
    }
    /**
     * 锁定登录账户行，使失败计数和锁定判断在并发登录下保持一致。
     *
     * @param username 符合平台账户编码约束的用户名
     * @return 已加行锁的未删除账户；用户名未命中时为 null
     */
    public Account accountForLogin(String username) {
        return first(jdbc.query("SELECT * FROM iam_users WHERE username=? AND deleted_at IS NULL FOR UPDATE", IdentityRepository::account, username));
    }
    /**
     * 从当前用户角色关系实时汇总去重的动作权限。
     *
     * @param userId 目标用户的唯一标识
     * @return 数据库当前角色关系中去重的动作权限集合；没有动作时为空集合
     */
    public Set<String> permissions(UUID userId) {
        return new HashSet<>(jdbc.queryForList("""
                SELECT DISTINCT a.action FROM iam_user_roles ur JOIN iam_role_actions a ON a.role_id=ur.role_id
                WHERE ur.user_id=?
                """, String.class, userId));
    }
    /**
     * 仅返回当前恢复代际中直接或经角色显式授权的有效主机。
     *
     * @param userId 目标用户的唯一标识
     * @param generation 目标身份或证明绑定的恢复代际
     * @return 当前用户在当前恢复代际被显式授权的有效主机标识集合；没有授权时为空集合
     */
    public Set<UUID> visibleHosts(UUID userId, String generation) {
        return new HashSet<>(jdbc.queryForList("""
                SELECT DISTINCT g.host_id FROM host_grants g JOIN hosts h ON h.id=g.host_id AND h.deleted_at IS NULL
                WHERE g.recovery_generation=? AND (g.user_id=? OR g.role_id IN
                    (SELECT role_id FROM iam_user_roles WHERE user_id=?))
                """, UUID.class, generation, userId, userId));
    }
    /**
     * 核对数据库会话归属、代际、认证版本和有效期，不单凭 Redis 令牌放行。
     *
     * @param subject 从 Redis 会话解析的用户、代际、认证版本和会话归属
     * @param now 平台用于时限判断与持久化的当前时刻
     * @return 数据库恰有一条归属、代际、认证版本和到期条件均匹配的有效会话时为 true
     */
    public boolean sessionActive(BrowserSessions.Subject subject, Instant now) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM iam_sessions WHERE session_id=? AND user_id=? AND recovery_generation=?
                    AND authentication_version=? AND revoked_at IS NULL AND expires_at>?
                """, Long.class, UUID.fromString(subject.sessionId()), subject.userId(), subject.generation(),
                subject.authenticationVersion(), java.sql.Timestamp.from(now));
        return Long.valueOf(1).equals(count);
    }
    /**
     * 将新会话登记为数据库权威，使用服务端时间设置八小时有效期。
     *
     * @param issued 刚签发的会话令牌、CSRF 令牌和会话标识
     * @param account 需要验证或记录登录结果的内部账户快照
     * @param now 平台用于时限判断与持久化的当前时刻
     */
    public void createSession(BrowserSessions.Issued issued, Account account, Instant now) {
        jdbc.update("""
                INSERT INTO iam_sessions(session_id,user_id,recovery_generation,authentication_version,created_at,expires_at)
                VALUES (?,?,?,?,?,?)
                """, issued.sessionId(), account.id(), account.generation(), account.authenticationVersion(),
                java.sql.Timestamp.from(now), java.sql.Timestamp.from(now.plusSeconds(28800)));
    }
    /**
     * 累计失败次数，第五次及之后设置十五分钟账户锁定。
     *
     * @param account 需要验证或记录登录结果的内部账户快照
     * @param now 平台用于时限判断与持久化的当前时刻
     */
    public void failedLogin(Account account, Instant now) {
        Instant unlock = account.failures() + 1 >= 5 ? now.plusSeconds(900) : null;
        jdbc.update("UPDATE iam_users SET login_failures=login_failures+1,locked_until=?,updated_at=? WHERE id=?",
                unlock == null ? null : java.sql.Timestamp.from(unlock), java.sql.Timestamp.from(now), account.id());
    }
    /**
     * 清空账户失败计数和锁定时间。
     *
     * @param userId 目标用户的唯一标识
     */
    public void clearLoginFailures(UUID userId) {
        jdbc.update("UPDATE iam_users SET login_failures=0,locked_until=NULL WHERE id=?", userId);
    }
    /**
     * 在锁定已过期后清空累计失败状态，开始新的尝试周期。
     *
     * @param userId 目标用户的唯一标识
     */
    public void resetExpiredLock(UUID userId) { clearLoginFailures(userId); }
    /**
     * 将空查询映射为空账户，供统一认证失败流程隐藏账户存在性。
     *
     * @param accounts 数据库查询得到的候选账户列表，允许为空
     * @return 列表首个账户；列表为空时为 null
     */
    private static Account first(List<Account> accounts) { return accounts.isEmpty() ? null : accounts.getFirst(); }
    /**
     * 将数据库行映射为包含认证版本、恢复代际与锁定状态的内部账户快照。
     *
     * @param row 当前 JDBC 查询返回的数据库行
     * @param index JDBC 行映射回调提供的行序号，本映射不依赖该值
     * @return 由当前数据库行映射的完整内部账户快照，包含可空锁定时间
     * @throws SQLException 读取当前数据库行的字段、数组或时间失败
     */
    private static Account account(ResultSet row, int index) throws SQLException {
        var lockedUntil = row.getTimestamp("locked_until");
        return new Account(row.getObject("id", UUID.class), row.getString("username"), row.getString("password_hash"),
                row.getBoolean("enabled"), row.getLong("permission_version"), row.getLong("authentication_version"),
                row.getString("recovery_generation"), row.getInt("login_failures"), lockedUntil == null ? null : lockedUntil.toInstant());
    }
}
