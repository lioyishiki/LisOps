package io.lisops.controlplane.identity.service.impl;

import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.identity.service.SessionRevocationService;
import java.time.Clock;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 在数据库会话权威中持久化退出状态并同步写入业务审计。 */
@Service("sessionRevocationService")
public class SessionRevocationServiceImpl implements SessionRevocationService {
    private final JdbcTemplate jdbc;
    private final AuditWriter audit;
    private final Clock clock;
    /**
     * 注入数据库、审计与时钟，保证退出状态和审计原子提交。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param audit 写入固定标识符事件的事务审计服务
     * @param clock 统一提供当前时刻的可替换时钟
     */
    public SessionRevocationServiceImpl(JdbcTemplate jdbc, AuditWriter audit, Clock clock) { this.jdbc = jdbc; this.audit = audit; this.clock = clock; }
    /**
     * 仅撤销属于当前用户的未撤销数据库会话，并在同一事务记录退出审计。
     *
     * @param sessionId 需要撤销且必须属于当前用户的数据库会话标识
     * @param userId 目标用户的唯一标识
     */
    @Transactional public void revoke(UUID sessionId, UUID userId) {
        jdbc.update("UPDATE iam_sessions SET revoked_at=? WHERE session_id=? AND user_id=? AND revoked_at IS NULL",
                java.sql.Timestamp.from(clock.instant()), sessionId, userId);
        audit.event(userId.toString(), "auth:logout", "session", "SUCCESS");
    }
}
