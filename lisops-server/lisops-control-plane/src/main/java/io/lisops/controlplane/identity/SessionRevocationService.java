package io.lisops.controlplane.identity;

import io.lisops.controlplane.audit.AuditWriter;
import java.time.Clock;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 在数据库会话权威中持久化退出状态并同步写入业务审计。 */
@Service
public class SessionRevocationService {
    private final JdbcTemplate jdbc;
    private final AuditWriter audit;
    private final Clock clock;
    /** 注入数据库、审计与时钟，保证退出状态和审计原子提交。 */
    public SessionRevocationService(JdbcTemplate jdbc, AuditWriter audit, Clock clock) { this.jdbc = jdbc; this.audit = audit; this.clock = clock; }
    /** 仅撤销属于当前用户的未撤销数据库会话，并在同一事务记录退出审计。 */
    @Transactional public void revoke(UUID sessionId, UUID userId) {
        jdbc.update("UPDATE iam_sessions SET revoked_at=? WHERE session_id=? AND user_id=? AND revoked_at IS NULL",
                java.sql.Timestamp.from(clock.instant()), sessionId, userId);
        audit.event(userId.toString(), "auth:logout", "session", "SUCCESS");
    }
}
