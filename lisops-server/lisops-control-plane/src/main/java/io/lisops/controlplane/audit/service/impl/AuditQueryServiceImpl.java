package io.lisops.controlplane.audit.service.impl;

import io.lisops.controlplane.audit.dto.AuditEvent;
import io.lisops.controlplane.audit.dto.AuditQuery;
import io.lisops.controlplane.audit.dto.AuditTypes.Page;
import io.lisops.controlplane.audit.service.AuditQueryService;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 在同一数据库快照中查询审计总数与经过白名单投影的分页事件。 */
@Service("auditQueryService")
public class AuditQueryServiceImpl implements AuditQueryService {
    private final JdbcTemplate jdbc;

    /**
     * 注入只用于审计读取的 JDBC 访问入口。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     */
    public AuditQueryServiceImpl(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 在可重复读快照中查询总数与当前页，只选择公开审计字段。
     *
     * @param query 已验证分页边界和格式的审计过滤条件
     * @return 当前页审计公开事件、过滤总数和请求分页边界
     */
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

    /**
     * 组合有值的过滤条件，并用参数绑定保持查询结构固定。
     *
     * @param query 已验证分页边界和格式的审计过滤条件
     * @param parameters 与 SQL 占位符顺序对应的绑定值列表
     * @return 含全部有值过滤项的参数化 WHERE 子句；未提供过滤项时为空字符串
     */
    private static String conditions(AuditQuery query, List<Object> parameters) {
        List<String> clauses = new ArrayList<>();
        append(clauses, parameters, "trace_id", query.traceId());
        append(clauses, parameters, "action", query.action());
        append(clauses, parameters, "outcome", query.outcome());
        append(clauses, parameters, "actor_id", query.actorId() == null ? null : query.actorId().toString());
        return clauses.isEmpty() ? "" : " WHERE " + String.join(" AND ", clauses);
    }

    /**
     * 为已知列添加等值条件和对应参数，跳过未提供的筛选值。
     *
     * @param clauses 按参数顺序累积的固定结构 SQL 条件列表
     * @param parameters 与 SQL 占位符顺序对应的绑定值列表
     * @param column 由内部代码指定的白名单审计列名
     * @param filter 可选审计过滤值；null 表示不添加该条件
     */
    private static void append(List<String> clauses, List<Object> parameters, String column, Object filter) {
        if (filter != null) {
            clauses.add(column + "=?");
            parameters.add(filter);
        }
    }

}
