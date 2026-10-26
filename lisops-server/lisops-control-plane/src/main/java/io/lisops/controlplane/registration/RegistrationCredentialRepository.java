package io.lisops.controlplane.registration;

import io.lisops.foundation.http.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class RegistrationCredentialRepository {
    private static final String METADATA_COLUMNS = "id,host_id,status,issued_by,issued_at,expires_at,consumed_at,revoked_at";
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public RegistrationCredentialRepository(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public CredentialMetadata insert(NewCredential credential) {
        Instant issuedAt = clock.instant();
        Instant expiresAt = issuedAt.plusSeconds(600);
        jdbc.update("""
                INSERT INTO registration_credentials(id,host_id,secret_digest,recovery_generation,
                    status,issued_by,issued_at,expires_at) VALUES (?,?,?,?,'ISSUED',?,?,?)
                """, credential.id(), credential.hostId(), credential.digest(), credential.generation(),
                credential.issuedBy(), Timestamp.from(issuedAt), Timestamp.from(expiresAt));
        return metadata(credential.id(), credential.hostId());
    }

    public void requireActiveHost(UUID hostId) {
        List<UUID> active = jdbc.queryForList("SELECT id FROM hosts WHERE id=? AND deleted_at IS NULL FOR SHARE",
                UUID.class, hostId);
        if (active.isEmpty()) throw missing();
    }

    public void lockRegistrationHost(UUID hostId) {
        List<UUID> active=jdbc.queryForList("SELECT id FROM hosts WHERE id=? AND deleted_at IS NULL FOR UPDATE",UUID.class,hostId);
        if (active.isEmpty()) throw missing();
    }

    public CredentialMetadata metadata(UUID id, UUID hostId) {
        List<CredentialMetadata> credentials = jdbc.query("SELECT " + METADATA_COLUMNS
                + " FROM registration_credentials WHERE id=? AND host_id=?", this::metadataRow, id, hostId);
        if (credentials.isEmpty()) throw missing();
        return credentials.getFirst();
    }

    public CredentialPage list(UUID hostId, int page, int size) {
        Long total = jdbc.queryForObject("SELECT count(*) FROM registration_credentials WHERE host_id=?", Long.class, hostId);
        List<CredentialMetadata> credentials = jdbc.query("SELECT " + METADATA_COLUMNS
                + " FROM registration_credentials WHERE host_id=? ORDER BY issued_at DESC,id LIMIT ? OFFSET ?",
                this::metadataRow, hostId, size, (page - 1) * size);
        return new CredentialPage(credentials, total, page, size);
    }

    public boolean revoke(UUID id, UUID hostId) {
        return jdbc.update("""
                UPDATE registration_credentials SET status='REVOKED',revoked_at=?
                WHERE id=? AND host_id=? AND status='ISSUED' AND expires_at>?
                """, Timestamp.from(clock.instant()), id, hostId, Timestamp.from(clock.instant())) == 1;
    }

    public void expire(UUID hostId) {
        jdbc.update("""
                UPDATE registration_credentials SET status='EXPIRED'
                WHERE host_id=? AND status='ISSUED' AND expires_at<=?
                """, hostId, Timestamp.from(clock.instant()));
    }

    public boolean consume(Consumption consumption) {
        return jdbc.update("""
                UPDATE registration_credentials c SET status='CONSUMED',consumed_at=clock_timestamp()
                WHERE c.id=? AND c.host_id=? AND c.recovery_generation=? AND c.secret_digest=? AND c.status='ISSUED'
                    AND c.expires_at>clock_timestamp() AND c.issued_at<=clock_timestamp()
                    AND EXISTS (SELECT 1 FROM iam_users u WHERE u.id=c.issued_by AND u.enabled=true
                        AND u.deleted_at IS NULL AND u.recovery_generation=c.recovery_generation)
                    AND EXISTS (SELECT 1 FROM iam_user_roles ur JOIN iam_role_actions a ON a.role_id=ur.role_id
                        WHERE ur.user_id=c.issued_by AND a.action='credential:issue')
                    AND EXISTS (SELECT 1 FROM host_grants g WHERE g.host_id=c.host_id
                        AND g.recovery_generation=c.recovery_generation AND (g.user_id=c.issued_by OR g.role_id IN
                            (SELECT role_id FROM iam_user_roles WHERE user_id=c.issued_by)))
                """, consumption.id(), consumption.hostId(), consumption.generation(), consumption.digest()) == 1;
    }

    public String digest(UUID id, UUID hostId) {
        List<String> digests = jdbc.queryForList("SELECT secret_digest FROM registration_credentials WHERE id=? AND host_id=?",
                String.class, id, hostId);
        return digests.isEmpty() ? null : digests.getFirst();
    }

    public UUID bind(UUID credentialId, UUID hostId, String generation) {
        UUID bindingId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO registration_bindings(id,credential_id,host_id,recovery_generation,bound_at)
                VALUES (?,?,?,?,clock_timestamp())
                """, bindingId, credentialId, hostId, generation);
        return bindingId;
    }

    private CredentialMetadata metadataRow(ResultSet row, int index) throws SQLException {
        return new CredentialMetadata(row.getObject("id", UUID.class), row.getObject("host_id", UUID.class),
                row.getString("status"), row.getObject("issued_by", UUID.class),
                row.getTimestamp("issued_at").toInstant(), row.getTimestamp("expires_at").toInstant(),
                instant(row.getTimestamp("consumed_at")), instant(row.getTimestamp("revoked_at")));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static ApiException missing() {
        return new ApiException("NOT_FOUND", "主机或注册凭证不存在", HttpStatus.NOT_FOUND);
    }

    public record NewCredential(UUID id, UUID hostId, String digest, String generation, UUID issuedBy) {
        @Override public String toString() { return "NewCredential[digest=REDACTED]"; }
    }

    public record Consumption(UUID id, UUID hostId, String generation, String digest) {
        @Override public String toString() { return "Consumption[digest=REDACTED]"; }
    }

    public record CredentialPage(List<CredentialMetadata> items, long total, int page, int size) {}
}
