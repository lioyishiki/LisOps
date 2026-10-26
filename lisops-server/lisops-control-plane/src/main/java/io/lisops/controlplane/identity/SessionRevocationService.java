package io.lisops.controlplane.identity;

import io.lisops.controlplane.audit.AuditWriter;
import java.time.Clock;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SessionRevocationService {
    private final JdbcTemplate jdbc;
    private final AuditWriter audit;
    private final Clock clock;
    public SessionRevocationService(JdbcTemplate jdbc, AuditWriter audit, Clock clock) { this.jdbc = jdbc; this.audit = audit; this.clock = clock; }
    @Transactional public void revoke(UUID sessionId, UUID userId) {
        jdbc.update("UPDATE iam_sessions SET revoked_at=? WHERE session_id=? AND user_id=? AND revoked_at IS NULL",
                java.sql.Timestamp.from(clock.instant()), sessionId, userId);
        audit.event(userId.toString(), "auth:logout", "session", "SUCCESS");
    }
}
