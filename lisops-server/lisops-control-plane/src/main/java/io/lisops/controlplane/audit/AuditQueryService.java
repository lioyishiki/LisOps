package io.lisops.controlplane.audit;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuditQueryService {
    private final JdbcTemplate jdbc;

    public AuditQueryService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(AuditQuery query) {
        List<Object> parameters = new ArrayList<>();
        String where = conditions(query, parameters);
        Long total = jdbc.queryForObject("SELECT count(*) FROM audit_events" + where, Long.class, parameters.toArray());
        parameters.add(query.size());
        parameters.add((query.page() - 1) * query.size());
        List<AuditEvent> events = jdbc.query("SELECT id,occurred_at,actor_id,action,target,outcome,trace_id,request_id FROM audit_events" + where
                        + " ORDER BY occurred_at DESC,id LIMIT ? OFFSET ?", (row, index) -> new AuditEvent(
                        row.getObject("id", UUID.class), row.getTimestamp("occurred_at").toInstant(),
                        row.getString("actor_id"), row.getString("action"), row.getString("target"),
                        row.getString("outcome"), row.getString("trace_id"), row.getString("request_id")), parameters.toArray());
        return new Page(events, total, query.page(), query.size());
    }

    private static String conditions(AuditQuery query, List<Object> parameters) {
        List<String> clauses = new ArrayList<>();
        append(clauses, parameters, "trace_id", query.traceId());
        append(clauses, parameters, "action", query.action());
        append(clauses, parameters, "outcome", query.outcome());
        append(clauses, parameters, "actor_id", query.actorId() == null ? null : query.actorId().toString());
        return clauses.isEmpty() ? "" : " WHERE " + String.join(" AND ", clauses);
    }

    private static void append(List<String> clauses, List<Object> parameters, String column, Object filter) {
        if (filter != null) {
            clauses.add(column + "=?");
            parameters.add(filter);
        }
    }

    public record Page(List<AuditEvent> items, long total, int page, int size) {}
}
