package io.lisops.controlplane.alerts.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertNotificationEvent;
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
public interface AlertNotificationMapper {
    /**
     * 读取已持久化重试意图。
     *
     * @param eventId 事件标识
     * @return 查询条件是否成立
     */
    @Select("""
            SELECT EXISTS(SELECT 1 FROM alert_consume_failures WHERE event_id=#{eventId})
            """)
    boolean hasFailure(@Param("eventId") EntityId eventId);

    /**
     * 核验事件是否存在于权威表。
     *
     * @param eventId 事件标识
     * @return SQL 计算的计数
     */
    @Select("""
            SELECT count(*) FROM alert_events WHERE id=#{eventId}
            """)
    long countEvent(@Param("eventId") EntityId eventId);

    /**
     * 仅在通知事务成功后删除重试意图。
     *
     * @param eventId 事件标识
     * @return 实际插入、更新或删除的行数
     */
    @Delete("""
            DELETE FROM alert_consume_failures WHERE event_id=#{eventId}
            """)
    int deleteFailure(@Param("eventId") EntityId eventId);

    /**
     * 有界标记耗尽自动尝试的事件。
     *
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE alert_consume_failures SET manual_review=true,reason='ATTEMPT_EXHAUSTED',updated_at=CURRENT_TIMESTAMP WHERE event_id IN (SELECT event_id FROM alert_consume_failures WHERE NOT manual_review AND attempts>=5 AND next_attempt_at<=CURRENT_TIMESTAMP LIMIT 1000)
            """)
    int exhaustRetries();

    /**
     * 锁定一个到期重试，跳过其他实例已持有的锁。
     *
     * @return 命中的记录；无匹配时为空列表
     */
    @Select("""
            SELECT event_id FROM alert_consume_failures WHERE NOT manual_review AND attempts<5 AND next_attempt_at<=CURRENT_TIMESTAMP ORDER BY next_attempt_at FOR UPDATE SKIP LOCKED LIMIT 1
            """)
    List<EntityId> retryCandidates();

    /**
     * 业务执行前持久计次，崩溃后仍受尝试预算约束。
     *
     * @param eventId 事件标识
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE alert_consume_failures SET attempts=attempts+1,next_attempt_at=CURRENT_TIMESTAMP+interval '30 seconds',updated_at=CURRENT_TIMESTAMP WHERE event_id=#{eventId}
            """)
    int leaseRetry(@Param("eventId") EntityId eventId);

    /**
     * 锁定并读取本次失败的累计尝试。
     *
     * @param eventId 事件标识
     * @return 查询字段或投影；无匹配时为空
     */
    @Select("""
            SELECT attempts FROM alert_consume_failures WHERE event_id=#{eventId} FOR UPDATE
            """)
    Integer retryAttempts(@Param("eventId") EntityId eventId);

    /**
     * 持久化下一次到期时刻及人工处置状态。
     *
     * @param eventId 事件标识
     * @param delay 退避秒数
     * @param manualReview 是否转人工处置
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE alert_consume_failures SET next_attempt_at=CURRENT_TIMESTAMP+(#{delay} * interval '1 second'),manual_review=#{manualReview},updated_at=CURRENT_TIMESTAMP WHERE event_id=#{eventId}
            """)
    int postponeRetry(@Param("eventId") EntityId eventId, @Param("delay") int delay, @Param("manualReview") boolean manualReview);

    /**
     * 站内通知与 inbox 去重必须共享外层事务。
     *
     * @param eventId 事件标识
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO alert_consumer_inbox(consumer_name,event_id) SELECT 'site-notifications',id FROM alert_events WHERE id=#{eventId} ON CONFLICT DO NOTHING
            """)
    int insertInbox(@Param("eventId") EntityId eventId);

    /**
     * 重读权威事件，不采用消息自报的主机和用户。
     *
     * @param eventId 事件标识
     * @return 查询字段或投影；无匹配时为空
     */
    @ConstructorArgs({
        @Arg(column="id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="host_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="alert_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="event_type", javaType=String.class),
        @Arg(column="occurred_at", javaType=Instant.class)
    })
    @Select("""
            SELECT * FROM alert_events WHERE id=#{eventId}
            """)
    AlertNotificationEvent event(@Param("eventId") EntityId eventId);

    /**
     * 以实时动作和主机授权确定站内通知接收者。
     *
     * @param hostId 事件所属主机
     * @return 命中的记录；无匹配时为空列表
     */
    @Select("""
            SELECT DISTINCT u.id FROM iam_users u JOIN iam_user_roles ur ON ur.user_id=u.id
            JOIN iam_role_actions ra ON ra.role_id=ur.role_id AND ra.action='alert:read'
            WHERE u.enabled AND u.deleted_at IS NULL AND EXISTS (
              SELECT 1 FROM host_grants g WHERE g.host_id=#{hostId} AND g.recovery_generation=u.recovery_generation
              AND (g.user_id=u.id OR g.role_id IN (SELECT role_id FROM iam_user_roles WHERE user_id=u.id)))
            """)
    List<EntityId> authorizedUsers(@Param("hostId") EntityId hostId);

    /**
     * 同一事件与用户只建立一个站内通知。
     *
     * @param id 通知标识
     * @param userId 授权用户
     * @param event 权威事件
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO alert_notifications(id,event_id,user_id,host_id,alert_id,event_type,occurred_at) VALUES (#{id},#{event.eventId},#{userId},#{event.hostId},#{event.alertId},#{event.eventType},#{event.occurredAt}) ON CONFLICT(event_id,user_id) DO NOTHING
            """)
    int insertNotification(@Param("id") EntityId id, @Param("userId") EntityId userId, @Param("event") AlertNotificationEvent event);

    /**
     * 首次失败只保存一个持久重试意图。
     *
     * @param eventId 事件标识
     * @return 实际插入、更新或删除的行数
     */
    @Insert("""
            INSERT INTO alert_consume_failures(event_id,attempts,next_attempt_at,reason) VALUES (#{eventId},1,CURRENT_TIMESTAMP+interval '5 seconds','BUSINESS_TRANSACTION_FAILED')
            ON CONFLICT(event_id) DO NOTHING
            """)
    int defer(@Param("eventId") EntityId eventId);
}
