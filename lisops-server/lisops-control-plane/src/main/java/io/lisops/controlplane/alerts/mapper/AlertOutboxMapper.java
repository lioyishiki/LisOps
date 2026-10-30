package io.lisops.controlplane.alerts.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertOutboxRow;
import io.lisops.controlplane.alerts.dto.AlertPublishCompletion;
import io.lisops.controlplane.alerts.dto.AlertPublishLease;
import io.lisops.controlplane.alerts.dto.AlertPublishStart;
import io.lisops.foundation.persistence.id.EntityIdTypeHandler;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 以 MyBatis 参数绑定执行原业务 SQL，锁与条件写入参与调用方事务。 */
@Mapper
public interface AlertOutboxMapper {
    /**
     * 有界标记八次自动尝试耗尽的待发意图。
     *
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE alert_outbox SET manual_review=true,last_reason='ATTEMPT_EXHAUSTED' WHERE event_id IN (SELECT event_id FROM alert_outbox WHERE published_at IS NULL AND attempt_no-retry_cycle_start>=8 AND NOT manual_review AND lease_until<CURRENT_TIMESTAMP LIMIT 1000)
            """)
    int exhaustAttempts();

    /**
     * 保留过期尝试历史，迟到结果不能覆盖。
     *
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE alert_publish_attempts SET completed_at=CURRENT_TIMESTAMP,reason='ATTEMPT_EXPIRED' WHERE id IN (SELECT id FROM alert_publish_attempts WHERE completed_at IS NULL AND deadline<=CURRENT_TIMESTAMP LIMIT 1000)
            """)
    int expireAttempts();

    /**
     * 按原稳定顺序锁定最早可发送事件。
     *
     * @return 命中的记录；无匹配时为空列表
     */
    @ConstructorArgs({
        @Arg(column="event_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="payload", javaType=String.class),
        @Arg(column="attempt_no", javaType=int.class)
    })
    @Select("""
            SELECT event_id,payload,attempt_no FROM alert_outbox
            WHERE published_at IS NULL AND NOT manual_review AND attempt_no-retry_cycle_start<8
            AND next_attempt_at<=CURRENT_TIMESTAMP AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP)
            ORDER BY created_at,event_id FOR UPDATE SKIP LOCKED LIMIT 1
            """)
    List<AlertOutboxRow> candidates();

    /**
     * 事务内建立十五秒租约。
     *
     * @param pending 独立尝试租约
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE alert_outbox SET current_attempt=#{pending.attemptId},attempt_no=#{pending.attemptNo},lease_until=CURRENT_TIMESTAMP+interval '15 seconds' WHERE event_id=#{pending.eventId}
            """)
    int lease(@Param("pending") AlertPublishLease pending);

    /**
     * 发送前锁定仍有效的当前租约。
     *
     * @param eventId 稳定事件
     * @return 命中的记录；无匹配时为空列表
     */
    @Select("""
            SELECT current_attempt FROM alert_outbox WHERE event_id=#{eventId} AND published_at IS NULL AND lease_until>CURRENT_TIMESTAMP FOR UPDATE
            """)
    List<EntityId> lockCurrent(@Param("eventId") EntityId eventId);

    /**
     * 已完成尝试不得被再次开始覆盖。
     *
     * @param start 精确尝试身份及截止
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO alert_publish_attempts(id,event_id,attempt_no,channel_generation,publish_sequence,routing_key,body_hash,started_at,deadline)
            VALUES (#{start.pending.attemptId},#{start.pending.eventId},#{start.pending.attemptNo},#{start.coordinates.generation},#{start.coordinates.sequence},'alert',#{start.bodyHash},#{start.startedAt},#{start.deadline}) ON CONFLICT(id) DO UPDATE SET
            channel_generation=EXCLUDED.channel_generation,publish_sequence=EXCLUDED.publish_sequence,
            started_at=EXCLUDED.started_at,deadline=EXCLUDED.deadline
            WHERE alert_publish_attempts.completed_at IS NULL
            """)
    int started(@Param("start") AlertPublishStart start);

    /**
     * 成功结论必须在五秒截止前提交。
     *
     * @param completion 联合仲裁结果
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE alert_publish_attempts SET returned=#{completion.returned},confirmed=#{completion.confirmed},reason=#{completion.reason},completed_at=CURRENT_TIMESTAMP WHERE id=#{completion.attemptId} AND completed_at IS NULL AND (#{completion.published}=false OR deadline>CURRENT_TIMESTAMP)
            """)
    int completeAttempt(@Param("completion") AlertPublishCompletion completion);

    /**
     * 当前尝试收到确认且无返回时才允许标记发布成功。
     *
     * @param pending 原尝试租约
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE alert_outbox SET published_at=CURRENT_TIMESTAMP,lease_until=NULL,last_reason=NULL WHERE event_id=#{pending.eventId} AND current_attempt=#{pending.attemptId} AND published_at IS NULL AND EXISTS (SELECT 1 FROM alert_publish_attempts a WHERE a.id=current_attempt AND a.confirmed=true AND a.returned=false AND a.reason='ACK_ROUTED')
            """)
    int publish(@Param("pending") AlertPublishLease pending);

    /**
     * 读取当前人工重试周期的起点。
     *
     * @param eventId 稳定事件
     * @return 查询字段或投影；无匹配时为空
     */
    @Select("""
            SELECT retry_cycle_start FROM alert_outbox WHERE event_id=#{eventId}
            """)
    Integer cycleStart(@Param("eventId") EntityId eventId);

    /**
     * 条件回写保持旧尝试无法覆盖新尝试。
     *
     * @param pending 原尝试租约
     * @param reason 失败原因
     * @param manualReview 是否转人工处置
     * @param nextAttemptAt 带抖动的下次时刻
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE alert_outbox SET lease_until=NULL,last_reason=#{reason},manual_review=#{manualReview},next_attempt_at=#{nextAttemptAt} WHERE event_id=#{pending.eventId} AND current_attempt=#{pending.attemptId} AND published_at IS NULL
            """)
    int postpone(@Param("pending") AlertPublishLease pending, @Param("reason") String reason, @Param("manualReview") boolean manualReview, @Param("nextAttemptAt") Instant nextAttemptAt);

    /**
     * 先清理七天已发布事件的尝试历史。
     *
     * @return 实际插入、更新或删除的行数
     */
    @Delete("""
            DELETE FROM alert_publish_attempts WHERE id IN (SELECT a.id FROM alert_publish_attempts a JOIN alert_outbox o ON o.event_id=a.event_id WHERE o.published_at<CURRENT_TIMESTAMP-interval '7 days' ORDER BY a.id LIMIT 1000)
            """)
    int cleanupAttempts();

    /**
     * 尝试历史清空后才清理已发布意图。
     *
     * @return 实际插入、更新或删除的行数
     */
    @Delete("""
            DELETE FROM alert_outbox WHERE event_id IN (SELECT o.event_id FROM alert_outbox o WHERE o.published_at<CURRENT_TIMESTAMP-interval '7 days' AND NOT EXISTS(SELECT 1 FROM alert_publish_attempts a WHERE a.event_id=o.event_id) ORDER BY o.event_id LIMIT 1000)
            """)
    int cleanupOutbox();

    /**
     * 未决发布及消费失败永不按TTL丢弃。
     *
     * @return 实际插入、更新或删除的行数
     */
    @Delete("""
            DELETE FROM alert_consumer_inbox WHERE (consumer_name,event_id) IN (SELECT i.consumer_name,i.event_id FROM alert_consumer_inbox i WHERE i.received_at<CURRENT_TIMESTAMP-interval '180 days' AND NOT EXISTS(SELECT 1 FROM alert_outbox o WHERE o.event_id=i.event_id AND o.published_at IS NULL) AND NOT EXISTS(SELECT 1 FROM alert_consume_failures f WHERE f.event_id=i.event_id) LIMIT 1000)
            """)
    int cleanupInbox();
}
