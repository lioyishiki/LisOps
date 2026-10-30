package io.lisops.controlplane.alerts.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertEvaluationRow;
import io.lisops.controlplane.alerts.dto.AlertLifecycleInsert;
import io.lisops.controlplane.alerts.dto.AlertOutboxCapacity;
import io.lisops.controlplane.alerts.dto.AlertTriggerInsert;
import io.lisops.controlplane.alerts.entity.AlertEvaluationState;
import io.lisops.foundation.persistence.id.EntityIdTypeHandler;
import java.time.Instant;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 以 MyBatis 参数绑定执行原业务 SQL，锁与条件写入参与调用方事务。 */
@Mapper
public interface AlertStateMapper {
    /**
     * 始终先锁规则，再锁评估窗口。
     *
     * @param ruleId 规则标识
     * @return 查询字段或投影；无匹配时为空
     */
    @Select("""
            SELECT id FROM alert_rules WHERE id=#{ruleId} FOR UPDATE
            """)
    EntityId lockRule(@Param("ruleId") EntityId ruleId);

    /**
     * 读取并锁定真实窗口权威。
     *
     * @param ruleId 规则标识
     * @return 查询字段或投影；无匹配时为空
     */
    @ConstructorArgs({
        @Arg(column="rule_version", javaType=long.class),
        @Arg(column="watermark", javaType=long.class),
        @Arg(column="latest_eligible", javaType=long.class),
        @Arg(column="trigger_start", javaType=long.class),
        @Arg(column="trigger_count", javaType=int.class),
        @Arg(column="recovery_start", javaType=long.class),
        @Arg(column="recovery_count", javaType=int.class),
        @Arg(column="active_alert_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="no_data_alert_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="created_at", javaType=Instant.class)
    })
    @Select("""
            SELECT * FROM alert_evaluation_state WHERE rule_id=#{ruleId} FOR UPDATE
            """)
    AlertEvaluationRow lockState(@Param("ruleId") EntityId ruleId);

    /**
     * 窗口与告警及outbox由外层事务一起提交。
     *
     * @param ruleId 规则标识
     * @param state 评估后的窗口
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE alert_evaluation_state SET rule_version=#{state.ruleVersion},watermark=#{state.watermark},latest_eligible=#{state.latestEligible},trigger_start=#{state.trigger.startedAt},trigger_count=#{state.trigger.points},
            recovery_start=#{state.recovery.startedAt},recovery_count=#{state.recovery.points},active_alert_id=#{state.activeAlertId},no_data_alert_id=#{state.noDataAlertId} WHERE rule_id=#{ruleId}
            """)
    int save(@Param("ruleId") EntityId ruleId, @Param("state") AlertEvaluationState state);

    /**
     * 建立新周期并保留原规则版本、来源及原因。
     *
     * @param trigger 告警周期字段
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO alerts(id,rule_id,rule_version,host_id,agent_id,fingerprint,kind,status,severity,started_at,reason)
            VALUES (#{trigger.id},#{trigger.rule.id},#{trigger.rule.configuration.version},#{trigger.rule.configuration.hostId},#{trigger.rule.configuration.agentId},#{trigger.fingerprint},#{trigger.kind},'FIRING',#{trigger.rule.configuration.severity},#{trigger.occurredAt},#{trigger.reason})
            """)
    int trigger(@Param("trigger") AlertTriggerInsert trigger);

    /**
     * 仅首次真实恢复会产生一次恢复事件。
     *
     * @param alertId 告警周期
     * @param occurredAt 恢复观测时刻
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE alerts SET status='RESOLVED',resolved_at=#{occurredAt},reason='RECOVERED' WHERE id=#{alertId} AND status<>'RESOLVED'
            """)
    int recover(@Param("alertId") EntityId alertId, @Param("occurredAt") Instant occurredAt);

    /**
     * 以原事务级 advisory lock 互斥容量裁决。
     *
     * @return 查询字段或投影；无匹配时为空
     */
    @Select("""
            SELECT pg_advisory_xact_lock(20505)
            """)
    String lockCapacity();

    /**
     * 在容量锁内计算未决事件预算及处置期限。
     *
     * @return 查询字段或投影；无匹配时为空
     */
    @ConstructorArgs({
        @Arg(column="events", javaType=long.class),
        @Arg(column="bytes", javaType=long.class),
        @Arg(column="overdue", javaType=boolean.class)
    })
    @Select("""
            SELECT count(*) AS events,coalesce(sum(octet_length(payload)),0) AS bytes,coalesce(bool_or(created_at<=CURRENT_TIMESTAMP-interval '30 days'),false) AS overdue FROM alert_outbox WHERE published_at IS NULL
            """)
    AlertOutboxCapacity capacity();

    /**
     * 保留三十天消费失败阻止新事件的保护。
     *
     * @return 查询条件是否成立
     */
    @Select("""
            SELECT EXISTS(SELECT 1 FROM alert_consume_failures WHERE created_at<=CURRENT_TIMESTAMP-interval '30 days')
            """)
    boolean overdueConsumption();

    /**
     * 周期与事件类型唯一约束防止重复事件。
     *
     * @param event 生命周期事件字段
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO alert_events(id,alert_id,host_id,event_type,occurred_at) VALUES (#{event.eventId},#{event.alertId},#{event.hostId},#{event.eventType},#{event.occurredAt}) ON CONFLICT(alert_id,event_type) DO NOTHING
            """)
    int insertEvent(@Param("event") AlertLifecycleInsert event);

    /**
     * 仅首次生命周期事件建立待发意图。
     *
     * @param eventId 稳定事件
     * @param payload 不可变稳定正文
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO alert_outbox(event_id,payload) VALUES (#{eventId},#{payload})
            """)
    int insertOutbox(@Param("eventId") EntityId eventId, @Param("payload") String payload);
}
