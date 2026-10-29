package io.lisops.controlplane.alerts.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertConsumeTotals;
import io.lisops.controlplane.alerts.dto.AlertDeliveryTotals;
import io.lisops.controlplane.alerts.dto.AlertTypes.Event;
import io.lisops.foundation.persistence.id.EntityIdTypeHandler;
import java.util.List;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 保存原投递恢复条件、事件顺序和聚合口径，SQL 由 MyBatis 绑定执行。 */
@Mapper
public interface AlertDeliveryMapper {
    /**
     * 查询告警所属主机，供业务按原顺序完成授权。
     *
     * @param alertId 告警标识
     * @return 命中的主机；不存在时为空列表
     */
    @Select("SELECT host_id FROM alerts WHERE id=#{alertId}")
    List<EntityId> hosts(@Param("alertId") EntityId alertId);

    /**
     * 仅恢复停止自动重试且没有活跃租约的未发布事件。
     *
     * @param alertId 告警标识
     * @return 本次恢复的原事件标识
     */
    @Select(value = """
            UPDATE alert_outbox SET manual_review=false,retry_cycle_start=attempt_no,next_attempt_at=CURRENT_TIMESTAMP,
            lease_until=NULL,last_reason='MANUAL_RETRY' WHERE event_id IN (SELECT id FROM alert_events WHERE alert_id=#{alertId})
            AND published_at IS NULL AND manual_review AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP)
            RETURNING event_id
            """, affectData = true)
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    List<EntityId> retryPublishing(@Param("alertId") EntityId alertId);

    /**
     * 为人工处置的消费事件开启新一轮有界重试，不修改事件载荷。
     *
     * @param alertId 告警标识
     * @return 本次恢复的消费事件标识
     */
    @Select(value = """
            UPDATE alert_consume_failures SET manual_review=false,attempts=0,next_attempt_at=CURRENT_TIMESTAMP,
            reason='MANUAL_RETRY',updated_at=CURRENT_TIMESTAMP
            WHERE event_id IN (SELECT id FROM alert_events WHERE alert_id=#{alertId}) AND manual_review RETURNING event_id
            """, affectData = true)
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    List<EntityId> retryConsuming(@Param("alertId") EntityId alertId);

    /**
     * 按原时间和事件标识顺序读取告警时间线。
     *
     * @param alertId 告警标识
     * @return 稳定排序的事件元数据
     */
    @ConstructorArgs({
        @Arg(column = "id", javaType = EntityId.class, typeHandler = EntityIdTypeHandler.class),
        @Arg(column = "event_type", javaType = String.class),
        @Arg(column = "occurred_at", javaType = java.time.Instant.class)
    })
    @Select("SELECT id,event_type,occurred_at FROM alert_events WHERE alert_id=#{alertId} ORDER BY occurred_at,id")
    List<Event> events(@Param("alertId") EntityId alertId);

    /**
     * 读取当前未发布事件的数量、总字节、最长等待及人工处置数量。
     *
     * @return 同一语句快照下的发布积压事实
     */
    @ConstructorArgs({
        @Arg(column = "events", javaType = long.class), @Arg(column = "bytes", javaType = long.class),
        @Arg(column = "oldest", javaType = long.class), @Arg(column = "manual", javaType = long.class)
    })
    @Select("SELECT count(*) AS events,coalesce(sum(octet_length(payload)),0) AS bytes,coalesce(extract(epoch FROM CURRENT_TIMESTAMP-min(created_at)),0) AS oldest,count(*) FILTER(WHERE manual_review) AS manual FROM alert_outbox WHERE published_at IS NULL")
    AlertDeliveryTotals publishingTotals();

    /**
     * 读取持久消费失败的人工处置数量和最长等待时间。
     *
     * @return 同一语句快照下的消费失败事实
     */
    @ConstructorArgs({@Arg(column = "manual", javaType = long.class), @Arg(column = "oldest", javaType = long.class)})
    @Select("SELECT count(*) FILTER(WHERE manual_review) AS manual,coalesce(extract(epoch FROM CURRENT_TIMESTAMP-min(created_at)),0) AS oldest FROM alert_consume_failures")
    AlertConsumeTotals consumingTotals();
}
