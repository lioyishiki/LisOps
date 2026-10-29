package io.lisops.controlplane.audit.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.controlplane.audit.dto.AuditTypes.FailedChange;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.audit.service.HostOperationChangeWriter;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.foundation.http.RequestContext;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 将实际已成功业务变更写入同事务，只允许不含秘密的固定字段。 */
@Component("hostOperationChangeWriter")
public class HostOperationChangeWriterImpl implements HostOperationChangeWriter {
    private static final Set<String> FIELDS=Set.of("hostId","agentId","ruleId","version","groupId","platform","registrationStatus","dimension","alias");
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final SecurityAccess access;
    private final AuditWriter audit;
    /**
     * 注入事务数据库、JSON、实时主体和审计。
     * @param jdbc 当前事务数据库
     * @param json JSON编码
     * @param access 当前主体
     * @param audit 标准审计
     */
    public HostOperationChangeWriterImpl(JdbcTemplate jdbc,ObjectMapper json,SecurityAccess access,AuditWriter audit) {
        this.jdbc=jdbc; this.json=json; this.access=access; this.audit=audit;
    }
    /**
     * 记录来自真实主机/规则写入用例的成功变更；禁止外部直接提交任意记录。
     * @param hostId 授权主机
     * @param action 固定业务动作
     * @param target 实际修改对象
     * @param safeFields 允许的标识/版本字段
     * @throws IllegalArgumentException 业务动作、允许字段名或字段内容不符合固定标识符白名单
     * @throws io.lisops.foundation.http.ApiException 当前请求无法重新核验出可信操作者身份
     * @throws org.springframework.dao.DataAccessException 真实主机变更或同事务成功审计的数据库写入失败
     * @throws IllegalStateException 允许字段无法编码为 JSON
     * @throws org.springframework.transaction.IllegalTransactionStateException 通过事务代理调用时没有可加入的既有业务事务
     */
    @Transactional(propagation=Propagation.MANDATORY)
    public void record(UUID hostId,String action,UUID target,Map<String,Object> safeFields) {
        if (!FIELDS.containsAll(safeFields.keySet()) || !action.matches("(?:host|alert-rule|metric-dimension):[a-z-]{1,32}"))
            throw new IllegalArgumentException("Change fields must be allowlisted");
        for (Object field:safeFields.values()) if (!(field instanceof Number) && !(field instanceof UUID)
                && (!(field instanceof String text) || !text.matches("[a-zA-Z0-9:_-]{0,128}")))
            throw new IllegalArgumentException("Change contains a non-identifier field");
        var actor=access.current(); var context=RequestContext.current();
        String correlation=context==null?UUID.randomUUID().toString():context.requestId();
        jdbc.update("INSERT INTO host_operation_changes(id,host_id,actor_id,action,outcome,correlation_id,safe_fields) VALUES (?,?,?,?,'SUCCESS',?,?::jsonb)",
                UUID.randomUUID(),hostId,actor.userId(),action,correlation,encode(safeFields));
        audit.event(actor.userId().toString(),action,target.toString(),"SUCCESS");
    }

    /**
     * 请求失败后仍保留真实主体和目标，独立事务不能被已回滚业务抹除。
     * @param change 已认证请求的失败事实，不含请求原文
     * @throws IllegalArgumentException 失败动作或结果不属于批准的固定值
     * @throws org.springframework.dao.DataAccessException 真实主机变更或同事务成功审计的数据库写入失败
     */
    @Transactional(propagation=Propagation.REQUIRES_NEW)
    public void failed(FailedChange change) {
        if (!Set.of("DENIED","FAILURE").contains(change.outcome())
                || !change.action().matches("(?:host|alert-rule|metric-dimension):[a-z-]{1,32}"))
            throw new IllegalArgumentException("Failed change must use a fixed action and outcome");
        var context=RequestContext.current();
        String correlation=context==null?UUID.randomUUID().toString():context.requestId();
        // 不存在的目标没有可引用主机；保留标准HTTP审计，不能伪造资产或触发外键错误。
        jdbc.update("""
                INSERT INTO host_operation_changes(id,host_id,actor_id,action,outcome,correlation_id,safe_fields)
                SELECT ?,?,?,?,?,?,'{}'::jsonb
                WHERE EXISTS(SELECT 1 FROM hosts WHERE id=?) AND EXISTS(SELECT 1 FROM iam_users WHERE id=?)
                """,UUID.randomUUID(),change.hostId(),change.actorId(),change.action(),change.outcome(),correlation,change.hostId(),change.actorId());
    }

    /**
     * 编码允许字段，不存储名称、地址、描述或自由文本。
     * @param fields 已验证字段
     * @return JSON对象
     * @throws IllegalStateException 允许字段无法编码为 JSON
     */
    private String encode(Map<String,Object> fields) {
        try { return json.writeValueAsString(fields); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Change fields cannot encode",failure); }
    }
}
