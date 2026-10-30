package io.lisops.controlplane.alerts.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertNotificationQuery;
import io.lisops.controlplane.alerts.dto.AlertTypes.Alert;
import io.lisops.controlplane.alerts.dto.AlertTypes.Filter;
import io.lisops.controlplane.alerts.dto.AlertTypes.Kind;
import io.lisops.controlplane.alerts.dto.AlertTypes.Notification;
import io.lisops.controlplane.alerts.dto.AlertTypes.Severity;
import io.lisops.controlplane.alerts.dto.AlertTypes.Status;
import io.lisops.foundation.persistence.id.EntityIdTypeHandler;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.apache.ibatis.annotations.Arg;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 以 MyBatis 参数绑定执行原业务 SQL，锁与条件写入参与调用方事务。 */
@Mapper
public interface AlertQueryMapper {
    /**
     * 先授权再按原排序读取当前页。
     *
     * @param filter 验证后的查询条件
     * @param hosts 非空授权主机集合
     * @param offset 页偏移
     * @return 命中的记录；无匹配时为空列表
     */
    @ConstructorArgs({
        @Arg(column="id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="rule_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="rule_version", javaType=long.class),
        @Arg(column="host_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="agent_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="kind", javaType=Kind.class),
        @Arg(column="status", javaType=Status.class),
        @Arg(column="severity", javaType=Severity.class),
        @Arg(column="started_at", javaType=Instant.class),
        @Arg(column="resolved_at", javaType=Instant.class),
        @Arg(column="acknowledged_at", javaType=Instant.class),
        @Arg(column="acknowledged_by", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="reason", javaType=String.class)
    })
    @Select("""
            <script>SELECT * FROM alerts WHERE host_id IN
            <foreach collection="hosts" item="host" open="(" separator="," close=")">#{host}</foreach>
            <if test="filter.status != null"> AND status=#{filter.status}</if> ORDER BY started_at DESC,id LIMIT #{filter.size} OFFSET #{offset}</script>
            """)
    List<Alert> page(@Param("filter") Filter filter, @Param("hosts") Set<EntityId> hosts, @Param("offset") long offset);

    /**
     * 页列表与总数使用相同主机和状态条件。
     *
     * @param filter 查询条件
     * @param hosts 非空授权主机集合
     * @return SQL 计算的计数
     */
    @Select("""
            <script>SELECT count(*) FROM alerts WHERE host_id IN
            <foreach collection="hosts" item="host" open="(" separator="," close=")">#{host}</foreach>
            <if test="filter.status != null"> AND status=#{filter.status}</if></script>
            """)
    long count(@Param("filter") Filter filter, @Param("hosts") Set<EntityId> hosts);

    /**
     * 读取事实后由服务复核当前主机权限。
     *
     * @param id 告警周期
     * @return 命中的记录；无匹配时为空列表
     */
    @ConstructorArgs({
        @Arg(column="id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="rule_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="rule_version", javaType=long.class),
        @Arg(column="host_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="agent_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="kind", javaType=Kind.class),
        @Arg(column="status", javaType=Status.class),
        @Arg(column="severity", javaType=Severity.class),
        @Arg(column="started_at", javaType=Instant.class),
        @Arg(column="resolved_at", javaType=Instant.class),
        @Arg(column="acknowledged_at", javaType=Instant.class),
        @Arg(column="acknowledged_by", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="reason", javaType=String.class)
    })
    @Select("""
            SELECT * FROM alerts WHERE id=#{id}
            """)
    List<Alert> find(@Param("id") EntityId id);

    /**
     * 仅首次人工确认写入，已确认和已恢复均保持原事实。
     *
     * @param id 告警周期
     * @param actor 首次确认者
     * @param now 服务端确认时间
     * @return 实际插入、更新或删除的行数
     */
    @Update("""
            UPDATE alerts SET status='ACKNOWLEDGED',acknowledged_at=#{now},acknowledged_by=#{actor} WHERE id=#{id} AND status='FIRING'
            """)
    int acknowledge(@Param("id") EntityId id, @Param("actor") EntityId actor, @Param("now") Instant now);

    /**
     * 通知必须同时属于当前用户及当前可见主机。
     *
     * @param query 当前用户及主机范围
     * @return 命中的记录；无匹配时为空列表
     */
    @ConstructorArgs({
        @Arg(column="id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="event_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="host_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="alert_id", javaType=EntityId.class, typeHandler=EntityIdTypeHandler.class),
        @Arg(column="event_type", javaType=String.class),
        @Arg(column="occurred_at", javaType=Instant.class)
    })
    @Select("""
            <script>SELECT * FROM alert_notifications WHERE user_id=#{query.userId} AND host_id IN
            <foreach collection="query.hosts" item="host" open="(" separator="," close=")">#{host}</foreach> ORDER BY occurred_at DESC,id LIMIT #{query.size} OFFSET #{query.offset}</script>
            """)
    List<Notification> notifications(@Param("query") AlertNotificationQuery query);

    /**
     * 总数保留用户和主机双重约束。
     *
     * @param query 当前用户及主机范围
     * @return SQL 计算的计数
     */
    @Select("""
            <script>SELECT count(*) FROM alert_notifications WHERE user_id=#{query.userId} AND host_id IN
            <foreach collection="query.hosts" item="host" open="(" separator="," close=")">#{host}</foreach></script>
            """)
    long notificationCount(@Param("query") AlertNotificationQuery query);
}
