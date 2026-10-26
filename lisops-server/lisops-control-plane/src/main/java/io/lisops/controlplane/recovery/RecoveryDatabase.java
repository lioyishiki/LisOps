package io.lisops.controlplane.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.PasswordHasher;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

final class RecoveryDatabase {
    private RecoveryDatabase() {}

    static Connection connect() throws SQLException {
        String url = RecoveryTool.environment("LISOPS_DB_URL");
        String schema = RecoveryTool.environment("LISOPS_DB_SCHEMA");
        if (!url.startsWith("jdbc:postgresql://") || !schema.matches("[a-z][a-z0-9_]{0,62}")) throw invalid();
        Connection connection = DriverManager.getConnection(url, RecoveryTool.environment("LISOPS_DB_MIGRATION_USERNAME"),
                RecoveryTool.environment("LISOPS_DB_MIGRATION_PASSWORD"));
        try {
            connection.setSchema(schema);
            connection.setAutoCommit(false);
            return connection;
        } catch (SQLException failure) {
            try { connection.close(); } catch (SQLException closingFailure) { failure.addSuppressed(closingFailure); }
            throw failure;
        }
    }

    static void isolate(Connection connection, String generation) {
        jdbc(connection).update("""
                UPDATE iam_users SET enabled=false,authentication_version=authentication_version+1,
                permission_version=permission_version+1,updated_at=clock_timestamp() WHERE recovery_generation<>?
                """, generation);
        jdbc(connection).update("""
                UPDATE agents SET status='REVOKED',revoked_at=COALESCE(revoked_at,clock_timestamp()),
                disconnect_reason='RECOVERY_ISOLATED',updated_at=clock_timestamp() WHERE recovery_generation<>?
                """,generation);
    }

    static void repairEpochFloor(Connection connection, JsonNode manifest) throws SQLException {
        requireTransaction(connection);
        long highWater=manifest.path("epochHighWaterH").longValue();
        JdbcTemplate jdbc=jdbc(connection);
        Long current=jdbc.queryForObject("SELECT high_water FROM agent_epoch_allocator WHERE singleton_id=1 FOR UPDATE",Long.class);
        if (current==null || highWater<0 || highWater>=9007199254740991L) throw invalid();
        long repaired=Math.max(current,highWater);
        if (repaired>=9007199254740991L) throw invalid();
        long firstNewToken=repaired+1;
        jdbc.update("UPDATE agent_epoch_allocator SET high_water=? WHERE singleton_id=1",firstNewToken);
        if (firstNewToken<=highWater) throw invalid();
        audit(jdbc).event("recovery-operator","agent:epoch-floor-repair",manifest.path("manifestId").textValue(),"SUCCESS");
    }

    static void requireEpochFloor(Connection connection, JsonNode manifest) throws SQLException {
        requireTransaction(connection);
        Long current=jdbc(connection).queryForObject("SELECT high_water FROM agent_epoch_allocator WHERE singleton_id=1 FOR UPDATE",Long.class);
        if (current==null || current<=manifest.path("epochHighWaterH").longValue()) throw invalid();
    }

    static void requireEmpty(Connection connection) {
        if (jdbc(connection).queryForObject("SELECT count(*) FROM iam_users", Long.class) != 0) throw invalid();
    }

    static void reproveAccount(Connection connection, JsonNode manifest, UUID userId) throws SQLException {
        requireTransaction(connection);
        RecoveryProofs proofs = RecoveryProofs.parse(manifest);
        RecoveryProofs.Account account = proofs.account(userId);
        JdbcTemplate jdbc = jdbc(connection);
        Map<String, UUID> roles = roleIds(jdbc, account.roleCodes());
        String hash = new PasswordHasher().hash(RecoveryTool.environment("LISOPS_RECOVERY_REPROVE_PASSWORD"));
        updateAccount(jdbc, userId, proofs.generation(), hash);
        replaceRoles(jdbc, account, roles, proofs);
        restoreGrants(jdbc, proofs, account, roles);
        audit(jdbc).event("recovery-operator", "identity:reprove", manifestTarget(manifest, userId), "SUCCESS");
    }

    static void requireReproved(Connection connection, JsonNode manifest) throws SQLException {
        requireTransaction(connection);
        RecoveryProofs proofs = RecoveryProofs.parse(manifest);
        JdbcTemplate jdbc = jdbc(connection);
        requireAccountScope(jdbc, proofs);
        for (RecoveryProofs.Account account : proofs.accounts().values()) requireAccountProof(jdbc, account, proofs);
        requireGrantProofs(jdbc, proofs);
    }

    private static void updateAccount(JdbcTemplate jdbc, UUID userId, String generation, String hash) {
        int changed = jdbc.update("""
                UPDATE iam_users SET password_hash=?,recovery_generation=?,enabled=true,
                authentication_version=authentication_version+1,permission_version=permission_version+1,
                login_failures=0,locked_until=NULL,updated_at=clock_timestamp() WHERE id=? AND deleted_at IS NULL
                """, hash, generation, userId);
        if (changed != 1) throw invalid();
    }

    private static void replaceRoles(JdbcTemplate jdbc, RecoveryProofs.Account account,
                                     Map<String, UUID> roles, RecoveryProofs proofs) {
        jdbc.update("DELETE FROM iam_user_roles WHERE user_id=?", account.userId());
        for (Map.Entry<String, UUID> role : roles.entrySet()) {
            jdbc.update("DELETE FROM iam_role_actions WHERE role_id=?", role.getValue());
            for (String action : proofs.role(role.getKey()).actions()) {
                jdbc.update("INSERT INTO iam_role_actions(role_id,action) VALUES (?,?)", role.getValue(), action);
            }
            jdbc.update("INSERT INTO iam_user_roles(user_id,role_id) VALUES (?,?)", account.userId(), role.getValue());
            audit(jdbc).event("recovery-operator", "role:reprove", role.getValue().toString(), "SUCCESS");
        }
    }

    private static void restoreGrants(JdbcTemplate jdbc, RecoveryProofs proofs, RecoveryProofs.Account account,
                                      Map<String, UUID> roles) {
        Set<UUID> selectedRoles = Set.copyOf(roles.values());
        for (RecoveryProofs.Grant grant : proofs.grants()) {
            if (account.userId().equals(grant.userId()) || grant.roleId() != null && selectedRoles.contains(grant.roleId())) {
                restoreGrant(jdbc, grant, proofs.generation());
            }
        }
    }

    private static void restoreGrant(JdbcTemplate jdbc, RecoveryProofs.Grant grant, String generation) {
        requireActiveHost(jdbc, grant.hostId());
        int changed = jdbc.update("UPDATE host_grants SET recovery_generation=? WHERE id=? AND host_id=? AND "
                + targetPredicate(grant) + " AND recovery_generation<>?", generation, grant.grantId(), grant.hostId(),
                grant.userId() != null ? grant.userId() : grant.roleId(), generation);
        if (changed == 1) audit(jdbc).event("recovery-operator", "host:reprove", grant.grantId().toString(), "SUCCESS");
        else requireCurrentGrant(jdbc, grant, generation);
    }

    private static void requireCurrentGrant(JdbcTemplate jdbc, RecoveryProofs.Grant grant, String generation) {
        Long matching = jdbc.queryForObject("SELECT count(*) FROM host_grants WHERE id=? AND host_id=? AND "
                + targetPredicate(grant) + " AND recovery_generation=?", Long.class, grant.grantId(), grant.hostId(),
                grant.userId() != null ? grant.userId() : grant.roleId(), generation);
        if (matching != 1) throw invalid();
    }

    private static void requireAccountScope(JdbcTemplate jdbc, RecoveryProofs proofs) {
        Set<UUID> enabled = new HashSet<>(jdbc.query("""
                SELECT id,recovery_generation FROM iam_users WHERE enabled=true AND deleted_at IS NULL
                """, (row, index) -> {
                    if (!proofs.generation().equals(row.getString("recovery_generation"))) throw invalid();
                    return row.getObject("id", UUID.class);
                }));
        if (!enabled.equals(proofs.accounts().keySet())) throw invalid();
    }

    private static void requireAccountProof(JdbcTemplate jdbc, RecoveryProofs.Account account, RecoveryProofs proofs) {
        Set<String> actualRoles = new HashSet<>(jdbc.queryForList("""
                SELECT r.code FROM iam_user_roles ur JOIN iam_roles r ON r.id=ur.role_id WHERE ur.user_id=?
                """, String.class, account.userId()));
        if (!actualRoles.equals(account.roleCodes())) throw invalid();
        Map<String, UUID> roles = roleIds(jdbc, account.roleCodes());
        for (Map.Entry<String, UUID> role : roles.entrySet()) {
            Set<String> actualActions = new HashSet<>(jdbc.queryForList(
                    "SELECT action FROM iam_role_actions WHERE role_id=?", String.class, role.getValue()));
            if (!actualActions.equals(proofs.role(role.getKey()).actions())) throw invalid();
        }
    }

    private static void requireGrantProofs(JdbcTemplate jdbc, RecoveryProofs proofs) {
        if (!currentGrants(jdbc, proofs.generation()).equals(proofs.grants())) throw invalid();
        Set<UUID> selectedRoles = assignedRoleIds(jdbc, proofs.accounts().keySet());
        for (RecoveryProofs.Grant grant : proofs.grants()) {
            requireActiveHost(jdbc, grant.hostId());
            if (grant.roleId() != null && !selectedRoles.contains(grant.roleId())) throw invalid();
        }
    }

    private static Set<RecoveryProofs.Grant> currentGrants(JdbcTemplate jdbc, String generation) {
        return new HashSet<>(jdbc.query("SELECT id,host_id,user_id,role_id FROM host_grants WHERE recovery_generation=?",
                (row, index) -> new RecoveryProofs.Grant(row.getObject("id", UUID.class), row.getObject("host_id", UUID.class),
                        row.getObject("user_id", UUID.class), row.getObject("role_id", UUID.class)), generation));
    }

    private static Set<UUID> assignedRoleIds(JdbcTemplate jdbc, Set<UUID> users) {
        Set<UUID> roleIds = new HashSet<>();
        for (UUID userId : users) roleIds.addAll(jdbc.queryForList("SELECT role_id FROM iam_user_roles WHERE user_id=?", UUID.class, userId));
        return roleIds;
    }

    private static Map<String, UUID> roleIds(JdbcTemplate jdbc, Set<String> codes) {
        Map<String, UUID> roles = new HashMap<>();
        for (String code : codes) {
            var matches = jdbc.queryForList("SELECT id FROM iam_roles WHERE code=? FOR UPDATE", UUID.class, code);
            if (matches.size() != 1) throw invalid();
            roles.put(code, matches.getFirst());
        }
        return roles;
    }

    private static void requireActiveHost(JdbcTemplate jdbc, UUID hostId) {
        if (jdbc.queryForList("SELECT id FROM hosts WHERE id=? AND deleted_at IS NULL FOR SHARE", UUID.class, hostId).size() != 1) throw invalid();
    }

    private static void requireTransaction(Connection connection) throws SQLException {
        if (connection.getAutoCommit()) throw invalid();
    }

    private static String targetPredicate(RecoveryProofs.Grant grant) {
        return grant.userId() != null ? "user_id=? AND role_id IS NULL" : "role_id=? AND user_id IS NULL";
    }

    private static JdbcTemplate jdbc(Connection connection) { return new JdbcTemplate(new SingleConnectionDataSource(connection, true)); }
    private static AuditWriter audit(JdbcTemplate jdbc) { return new AuditWriter(jdbc, Clock.systemUTC()); }
    private static String manifestTarget(JsonNode manifest, UUID userId) { return RecoveryManifest.text(manifest, "manifestId") + "/" + userId; }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Recovery proof does not match the isolated database scope"); }
}
