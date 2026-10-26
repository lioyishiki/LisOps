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

/** 持久化一次性注册凭证及主机绑定，消费时重新校验签发者权限。 */
@Repository
public class RegistrationCredentialRepository {
    private static final String METADATA_COLUMNS = "id,host_id,status,issued_by,issued_at,expires_at,consumed_at,revoked_at";
    private final JdbcTemplate jdbc;
    private final Clock clock;

    /** 注入 JDBC 与可替换服务端时钟，统一凭证时效判断。 */
    public RegistrationCredentialRepository(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** 使用服务端时钟保存仅含摘要的十分钟凭证，并返回安全元数据。 */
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

    /** 共享锁定有效主机，防止凭证读取或签发与主机删除交错。 */
    public void requireActiveHost(UUID hostId) {
        List<UUID> active = jdbc.queryForList("SELECT id FROM hosts WHERE id=? AND deleted_at IS NULL FOR SHARE",
                UUID.class, hostId);
        if (active.isEmpty()) throw missing();
    }

    /** 消费前排他锁定主机，避免并发注册在更新登记状态时产生锁升级死锁。 */
    public void lockRegistrationHost(UUID hostId) {
        List<UUID> active=jdbc.queryForList("SELECT id FROM hosts WHERE id=? AND deleted_at IS NULL FOR UPDATE",UUID.class,hostId);
        if (active.isEmpty()) throw missing();
    }

    /** 只读取属于指定主机的凭证公开元数据。 */
    public CredentialMetadata metadata(UUID id, UUID hostId) {
        List<CredentialMetadata> credentials = jdbc.query("SELECT " + METADATA_COLUMNS
                + " FROM registration_credentials WHERE id=? AND host_id=?", this::metadataRow, id, hostId);
        if (credentials.isEmpty()) throw missing();
        return credentials.getFirst();
    }

    /** 按签发时间和稳定标识返回主机凭证分页。 */
    public CredentialPage list(UUID hostId, int page, int size) {
        Long total = jdbc.queryForObject("SELECT count(*) FROM registration_credentials WHERE host_id=?", Long.class, hostId);
        List<CredentialMetadata> credentials = jdbc.query("SELECT " + METADATA_COLUMNS
                + " FROM registration_credentials WHERE host_id=? ORDER BY issued_at DESC,id LIMIT ? OFFSET ?",
                this::metadataRow, hostId, size, (page - 1) * size);
        return new CredentialPage(credentials, total, page, size);
    }

    /** 仅将未过期且未消费的已签发凭证改为撤销状态。 */
    public boolean revoke(UUID id, UUID hostId) {
        return jdbc.update("""
                UPDATE registration_credentials SET status='REVOKED',revoked_at=?
                WHERE id=? AND host_id=? AND status='ISSUED' AND expires_at>?
                """, Timestamp.from(clock.instant()), id, hostId, Timestamp.from(clock.instant())) == 1;
    }

    /** 按服务端时间将已到期的已签发凭证归并为过期状态。 */
    public void expire(UUID hostId) {
        jdbc.update("""
                UPDATE registration_credentials SET status='EXPIRED'
                WHERE host_id=? AND status='ISSUED' AND expires_at<=?
                """, hostId, Timestamp.from(clock.instant()));
    }

    /** 以单条条件更新核对凭证时效、摘要、代际以及签发者当前动作和主机授权。 */
    public boolean consume(Consumption consumption) {
        // 签发时的授权可能已被撤销，消费条件必须再次核对当前签发者和主机权限。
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

    /** 只读取指定主机凭证的内部摘要，缺失时返回空值供恒定时间比较拒绝。 */
    public String digest(UUID id, UUID hostId) {
        List<String> digests = jdbc.queryForList("SELECT secret_digest FROM registration_credentials WHERE id=? AND host_id=?",
                String.class, id, hostId);
        return digests.isEmpty() ? null : digests.getFirst();
    }

    /** 建立凭证与主机的注册绑定，唯一约束阻止重复消费形成多个绑定。 */
    public UUID bind(UUID credentialId, UUID hostId, String generation) {
        UUID bindingId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO registration_bindings(id,credential_id,host_id,recovery_generation,bound_at)
                VALUES (?,?,?,?,clock_timestamp())
                """, bindingId, credentialId, hostId, generation);
        return bindingId;
    }

    /** 映射凭证生命周期视图，保留尚未消费或撤销的空时间。 */
    private CredentialMetadata metadataRow(ResultSet row, int index) throws SQLException {
        return new CredentialMetadata(row.getObject("id", UUID.class), row.getObject("host_id", UUID.class),
                row.getString("status"), row.getObject("issued_by", UUID.class),
                row.getTimestamp("issued_at").toInstant(), row.getTimestamp("expires_at").toInstant(),
                instant(row.getTimestamp("consumed_at")), instant(row.getTimestamp("revoked_at")));
    }

    /** 将可空数据库时间转换为可空 Instant。 */
    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    /** 对不存在或不属于该主机的注册凭证返回统一未找到错误。 */
    private static ApiException missing() {
        return new ApiException("NOT_FOUND", "主机或注册凭证不存在", HttpStatus.NOT_FOUND);
    }

    /** 承载待持久化凭证的摘要、主机、代际和签发者。 */
    public record NewCredential(UUID id, UUID hostId, String digest, String generation, UUID issuedBy) {
        /** 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。 */
        @Override public String toString() { return "NewCredential[digest=REDACTED]"; }
    }

    /** 承载原子消费凭证时必须匹配的身份与摘要条件。 */
    public record Consumption(UUID id, UUID hostId, String generation, String digest) {
        /** 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。 */
        @Override public String toString() { return "Consumption[digest=REDACTED]"; }
    }

    /** 承载不含秘密的注册凭证分页元数据。 */
    public record CredentialPage(List<CredentialMetadata> items, long total, int page, int size) {}
}
