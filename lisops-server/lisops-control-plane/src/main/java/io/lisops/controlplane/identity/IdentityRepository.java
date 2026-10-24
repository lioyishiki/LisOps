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

@Repository
public class IdentityRepository {
    private final JdbcTemplate jdbc;
    public IdentityRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public record Account(UUID id, String username, String passwordHash, boolean enabled, long permissionVersion,
                          long authenticationVersion, String generation, int failures, Instant lockedUntil) {
        @Override public String toString() { return "Account[id=" + id + ", credentials=REDACTED]"; }
    }

    public Account account(UUID id) {
        return first(jdbc.query("SELECT * FROM iam_users WHERE id=? AND deleted_at IS NULL", IdentityRepository::account, id));
    }
    public Account accountForLogin(String username) {
        return first(jdbc.query("SELECT * FROM iam_users WHERE username=? AND deleted_at IS NULL FOR UPDATE", IdentityRepository::account, username));
    }
    public Set<String> permissions(UUID userId) {
        return new HashSet<>(jdbc.queryForList("""
                SELECT DISTINCT a.action FROM iam_user_roles ur JOIN iam_role_actions a ON a.role_id=ur.role_id
                WHERE ur.user_id=?
                """, String.class, userId));
    }
    public Set<UUID> visibleHosts(UUID userId, String generation) {
        return new HashSet<>(jdbc.queryForList("""
                SELECT DISTINCT g.host_id FROM host_grants g JOIN hosts h ON h.id=g.host_id AND h.deleted_at IS NULL
                WHERE g.recovery_generation=? AND (g.user_id=? OR g.role_id IN
                    (SELECT role_id FROM iam_user_roles WHERE user_id=?))
                """, UUID.class, generation, userId, userId));
    }
    public boolean sessionActive(BrowserSessions.Subject subject, Instant now) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM iam_sessions WHERE session_id=? AND user_id=? AND recovery_generation=?
                    AND authentication_version=? AND revoked_at IS NULL AND expires_at>?
                """, Long.class, UUID.fromString(subject.sessionId()), subject.userId(), subject.generation(),
                subject.authenticationVersion(), java.sql.Timestamp.from(now));
        return Long.valueOf(1).equals(count);
    }
    public void createSession(BrowserSessions.Issued issued, Account account, Instant now) {
        jdbc.update("""
                INSERT INTO iam_sessions(session_id,user_id,recovery_generation,authentication_version,created_at,expires_at)
                VALUES (?,?,?,?,?,?)
                """, issued.sessionId(), account.id(), account.generation(), account.authenticationVersion(),
                java.sql.Timestamp.from(now), java.sql.Timestamp.from(now.plusSeconds(28800)));
    }
    public void failedLogin(Account account, Instant now) {
        Instant unlock = account.failures() + 1 >= 5 ? now.plusSeconds(900) : null;
        jdbc.update("UPDATE iam_users SET login_failures=login_failures+1,locked_until=?,updated_at=? WHERE id=?",
                unlock == null ? null : java.sql.Timestamp.from(unlock), java.sql.Timestamp.from(now), account.id());
    }
    public void clearLoginFailures(UUID userId) {
        jdbc.update("UPDATE iam_users SET login_failures=0,locked_until=NULL WHERE id=?", userId);
    }
    public void resetExpiredLock(UUID userId) { clearLoginFailures(userId); }
    private static Account first(List<Account> accounts) { return accounts.isEmpty() ? null : accounts.getFirst(); }
    private static Account account(ResultSet row, int index) throws SQLException {
        var lockedUntil = row.getTimestamp("locked_until");
        return new Account(row.getObject("id", UUID.class), row.getString("username"), row.getString("password_hash"),
                row.getBoolean("enabled"), row.getLong("permission_version"), row.getLong("authentication_version"),
                row.getString("recovery_generation"), row.getInt("login_failures"), lockedUntil == null ? null : lockedUntil.toInstant());
    }
}
