package io.lisops.controlplane.audit.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.dto.AuditEvent;
import io.lisops.controlplane.audit.dto.AuditEventInsert;
import io.lisops.controlplane.audit.dto.AuditSearch;
import io.lisops.controlplane.audit.dto.HostOperationChangeInsert;
import io.lisops.foundation.persistence.id.EntityIdTypeHandler;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 以 MyBatis 参数绑定执行原业务 SQL，锁与条件写入参与调用方事务。 */
@Mapper
public interface AuditMapper {
    /**
     * 审计内容及规范哈希在原业务事务内一起保存。
     *
     * @param event 规范审计事件
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO audit_events(id,occurred_at,actor_id,action,target,outcome,trace_id,request_id,event_hash)
            VALUES (#{event.id},#{event.occurredAt},#{event.actorId},#{event.action},#{event.target},#{event.outcome},#{event.traceId},#{event.requestId},#{event.eventHash})
            """)
    int insert(@Param("event") AuditEventInsert event);

    /** 四项可选条件保持原顺序，并全部由框架绑定参数。 */
    String FILTERS="""
            <where>
              <if test="search.query.traceId != null">trace_id=#{search.query.traceId}</if>
              <if test="search.query.action != null">AND action=#{search.query.action}</if>
              <if test="search.query.outcome != null">AND outcome=#{search.query.outcome}</if>
              <if test="search.actorId != null">AND actor_id=#{search.actorId}</if>
            </where>
            """;

    /**
     * 读取可重复读快照中的过滤总数。
     * @param search 规范绑定参数
     * @return 过滤范围的事件总数
     */
    @Select("<script>SELECT count(*) FROM audit_events "+FILTERS+"</script>")
    long count(@Param("search") AuditSearch search);

    /**
     * 只读取公开字段，内部内容摘要不进入查询结果。
     * @param search 规范绑定参数及页偏移
     * @return 原排序下的当前页公开事件
     */
    @ConstructorArgs({
        @Arg(column="id",javaType=EntityId.class,typeHandler=EntityIdTypeHandler.class),
        @Arg(column="occurred_at",javaType=Instant.class),
        @Arg(column="actor_id",javaType=String.class), @Arg(column="action",javaType=String.class),
        @Arg(column="target",javaType=String.class), @Arg(column="outcome",javaType=String.class),
        @Arg(column="trace_id",javaType=String.class), @Arg(column="request_id",javaType=String.class)
    })
    @Select("<script>SELECT id,occurred_at,actor_id,action,target,outcome,trace_id,request_id FROM audit_events "
            +FILTERS+" ORDER BY occurred_at DESC,id LIMIT #{search.query.size} OFFSET #{search.offset}</script>")
    List<AuditEvent> page(@Param("search") AuditSearch search);

    /**
     * 成功变更与标准审计共享外层事务。
     *
     * @param change 实际成功变更
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO host_operation_changes(id,host_id,actor_id,action,outcome,correlation_id,safe_fields) VALUES (#{change.id},#{change.hostId},#{change.actorId},#{change.action},'SUCCESS',#{change.correlationId},#{change.safeFields}::jsonb)
            """)
    int insertChange(@Param("change") HostOperationChangeInsert change);

    /**
     * 不存在的主体或目标不能生成悬空的主机变更事实。
     *
     * @param change 真实失败请求目标
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO host_operation_changes(id,host_id,actor_id,action,outcome,correlation_id,safe_fields)
            SELECT #{change.id},#{change.hostId},#{change.actorId},#{change.action},#{change.outcome},#{change.correlationId},'{}'::jsonb
            WHERE EXISTS(SELECT 1 FROM hosts WHERE id=#{change.hostId}) AND EXISTS(SELECT 1 FROM iam_users WHERE id=#{change.actorId})
            """)
    int insertFailure(@Param("change") HostOperationChangeInsert change);

    /**
     * 失败更新只能归属于权威规则表中的主机。
     *
     * @param ruleId 实际规则标识
     * @return 命中的记录；无匹配时为空列表
     */
    @Select("""
            SELECT host_id FROM alert_rules WHERE id=#{ruleId}
            """)
    List<EntityId> ruleHosts(@Param("ruleId") EntityId ruleId);
}
