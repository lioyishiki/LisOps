package io.lisops.controlplane.identity;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.foundation.security.TrustedRecovery;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BootstrapAdminService {
    private final JdbcTemplate jdbc;
    private final PasswordHasher passwords;
    private final TrustedRecovery recovery;
    private final AuditWriter audit;
    public BootstrapAdminService(JdbcTemplate jdbc, PasswordHasher passwords, TrustedRecovery recovery, AuditWriter audit) {
        this.jdbc = jdbc; this.passwords = passwords; this.recovery = recovery; this.audit = audit;
    }
    public boolean requiresInitialization() { return Long.valueOf(0).equals(jdbc.queryForObject("SELECT count(*) FROM iam_users", Long.class)); }

    @Transactional public boolean initialize(String username, String password) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(64473133003)", Object.class);
        if (!requiresInitialization()) return false;
        if (username == null || !username.matches("[a-z0-9][a-z0-9_.-]{2,63}")) throw new IllegalArgumentException("bootstrap username invalid");
        UUID userId = UUID.randomUUID();
        String generation = recovery.current().generation();
        jdbc.update("INSERT INTO iam_users(id,username,password_hash,recovery_generation) VALUES (?,?,?,?)",
                userId, username, passwords.hash(password), generation);
        jdbc.update("INSERT INTO iam_user_roles(user_id,role_id) SELECT ?,id FROM iam_roles WHERE code='ADMIN'", userId);
        audit.event(userId.toString(), "identity:bootstrap", userId.toString(), "SUCCESS");
        return true;
    }
}
