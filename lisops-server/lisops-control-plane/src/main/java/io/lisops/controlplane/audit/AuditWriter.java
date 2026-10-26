package io.lisops.controlplane.audit;

import io.lisops.foundation.http.RequestContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 以业务事务或独立拒绝事务写入只包含标识符的审计事件。 */
@Service
public class AuditWriter {
    private final JdbcTemplate jdbc;
    private final Clock clock;

    /** 注入事务 JDBC 与 UTC 时钟，使事件和业务提交使用同一连接权威。 */
    public AuditWriter(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** 要求现有业务事务，确保成功审计不会脱离业务变更单独提交。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void event(String actorId, String action, String target, String outcome) {
        insert(actorId, action, target, outcome);
    }

    /** 使用独立事务记录拒绝或失败事件，避免调用方回滚抹除证据。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void denied(String actorId, String action, String target, String outcome) {
        insert(actorId, action, target, outcome);
    }

    /** 生成事件标识与微秒时间，绑定请求追踪信息并保存事件内容摘要。 */
    private void insert(String actorId, String action, String target, String outcome) {
        validate(actorId, action, target, outcome);
        UUID id = UUID.randomUUID();
        Instant occurredAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        RequestContext context = RequestContext.current();
        String traceId = context == null ? UUID.randomUUID().toString().replace("-", "") : context.traceId();
        String requestId = context == null ? UUID.randomUUID().toString() : context.requestId();
        String canonical = String.join("\n", id.toString(), occurredAt.toString(), actorId, action,
                target, outcome, traceId, requestId);
        jdbc.update("""
                INSERT INTO audit_events(id,occurred_at,actor_id,action,target,outcome,trace_id,request_id,event_hash)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, id, Timestamp.from(occurredAt), actorId, action, target, outcome, traceId, requestId, digest(canonical));
    }

    /** 只允许标识符和固定结果值，防止密码、任意文本等敏感内容进入审计。 */
    private static void validate(String actorId, String action, String target, String outcome) {
        if (!actorId.matches("[a-zA-Z0-9:_-]{1,64}") || !action.matches("[a-zA-Z0-9:_.-]{1,64}")
                || !target.matches("[a-zA-Z0-9:_./-]{1,192}")
                || !Set.of("SUCCESS", "DENIED", "FAILURE").contains(outcome)) {
            throw new IllegalArgumentException("Audit event must contain identifiers and a fixed outcome only");
        }
    }

    /** 计算规范审计内容的 SHA-256 十六进制摘要。 */
    private static String digest(String canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is required", unavailable);
        }
    }
}
