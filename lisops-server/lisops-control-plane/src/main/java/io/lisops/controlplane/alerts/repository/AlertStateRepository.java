package io.lisops.controlplane.alerts.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.controlplane.alerts.dto.AlertTypes;
import io.lisops.controlplane.alerts.entity.AlertEvaluationState;
import io.lisops.controlplane.alerts.validation.AlertFingerprint;
import io.lisops.controlplane.alerts.validation.ThresholdWindow;
import io.lisops.foundation.http.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 以数据库行锁序列化窗口、告警生命周期及outbox写入。 */
@Repository
public class AlertStateRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    /**
     * 注入事务数据库与事件JSON编码。
     * @param jdbc 当前事务数据库
     * @param json JSON编码
     */
    public AlertStateRepository(JdbcTemplate jdbc,ObjectMapper json) { this.jdbc=jdbc; this.json=json; }

    /**
     * 锁定规则和窗口，防止编辑配置及双评估者交错提交。
     * @param ruleId 规则标识
     * @return 当前持久窗口
     * @throws org.springframework.dao.DataAccessException 告警窗口、生命周期或待发意图的数据库操作失败
     */
    public AlertEvaluationState lock(UUID ruleId) {
        jdbc.queryForObject("SELECT id FROM alert_rules WHERE id=? FOR UPDATE",UUID.class,ruleId);
        return jdbc.queryForObject("SELECT * FROM alert_evaluation_state WHERE rule_id=? FOR UPDATE",this::state,ruleId);
    }
    /**
     * 保留水位但清除旧版本连续窗口。
     * @param state 当前窗口
     * @param ruleVersion 最新规则版本
     */
    public void fence(AlertEvaluationState state,long ruleVersion) {
        if (state.ruleVersion==ruleVersion) return;
        state.ruleVersion=ruleVersion;
        state.trigger=new ThresholdWindow(0,0); state.recovery=new ThresholdWindow(0,0);
    }
    /**
     * 保存与告警/outbox同事务的窗口权威。
     * @param ruleId 规则标识
     * @param state 已完成评估的窗口
     * @throws org.springframework.dao.DataAccessException 告警窗口、生命周期或待发意图的数据库操作失败
     */
    public void save(UUID ruleId,AlertEvaluationState state) {
        jdbc.update("""
                UPDATE alert_evaluation_state SET rule_version=?,watermark=?,latest_eligible=?,trigger_start=?,trigger_count=?,
                recovery_start=?,recovery_count=?,active_alert_id=?,no_data_alert_id=? WHERE rule_id=?
                """,state.ruleVersion,state.watermark,state.latestEligible,state.trigger.startedAt(),state.trigger.points(),
                state.recovery.startedAt(),state.recovery.points(),state.activeAlertId,state.noDataAlertId,ruleId);
    }
    /**
     * 建立一个新的告警周期并写唯一触发事件。
     * @param rule 当前规则
     * @param kind 阈值/无数据
     * @param occurredAt 业务发生时间
     * @return 新告警周期标识
     * @throws org.springframework.dao.DataAccessException 告警窗口、生命周期或待发意图的数据库操作失败
     * @throws io.lisops.foundation.http.ApiException 待发容量达到保护阈值，或存在超过三十天的未决投递
     * @throws IllegalStateException 稳定生命周期事件无法编码为 JSON
     */
    public UUID trigger(AlertTypes.Rule rule,AlertTypes.Kind kind,Instant occurredAt) {
        assertCapacity(); UUID id=UUID.randomUUID(); var configuration=rule.configuration();
        jdbc.update("""
                INSERT INTO alerts(id,rule_id,rule_version,host_id,agent_id,fingerprint,kind,status,severity,started_at,reason)
                VALUES (?,?,?,?,?,?,?,'FIRING',?,?,?)
                """,id,rule.id(),configuration.version(),configuration.hostId(),configuration.agentId(),AlertFingerprint.of(rule,kind),
                kind.name(),configuration.severity().name(),Timestamp.from(occurredAt),kind==AlertTypes.Kind.NO_DATA?"NO_DATA_60S":"THRESHOLD_180S");
        event(id,configuration.hostId(),"TRIGGERED",occurredAt); return id;
    }
    /**
     * 仅在真实恢复条件成立时结束周期，并写一次恢复事件。
     * @param alertId 当前活动告警
     * @param hostId 所属主机
     * @param occurredAt 恢复观测时间
     * @throws org.springframework.dao.DataAccessException 告警窗口、生命周期或待发意图的数据库操作失败
     * @throws io.lisops.foundation.http.ApiException 待发容量达到保护阈值，或存在超过三十天的未决投递
     * @throws IllegalStateException 稳定生命周期事件无法编码为 JSON
     */
    public void recover(UUID alertId,UUID hostId,Instant occurredAt) {
        assertCapacity();
        if (jdbc.update("UPDATE alerts SET status='RESOLVED',resolved_at=?,reason='RECOVERED' WHERE id=? AND status<>'RESOLVED'",Timestamp.from(occurredAt),alertId)==1)
            event(alertId,hostId,"RECOVERED",occurredAt);
    }
    /**
     * 对待发容量施加事务级互斥，拒绝新事件而保留已有意图。
     * @throws org.springframework.dao.DataAccessException 告警窗口、生命周期或待发意图的数据库操作失败
     * @throws io.lisops.foundation.http.ApiException 待发容量达到保护阈值，或存在超过三十天的未决投递
     */
    private void assertCapacity() {
        jdbc.execute("SELECT pg_advisory_xact_lock(20505)");
        var totals=jdbc.queryForMap("SELECT count(*) AS events,coalesce(sum(octet_length(payload)),0) AS bytes,coalesce(bool_or(created_at<=CURRENT_TIMESTAMP-interval '30 days'),false) AS overdue FROM alert_outbox WHERE published_at IS NULL");
        if (((Number)totals.get("events")).longValue()>=42500 || ((Number)totals.get("bytes")).longValue()>=228170137)
            throw new ApiException("ALERT_OUTBOX_BACKPRESSURE","告警事件待发容量达到保护阈值",HttpStatus.TOO_MANY_REQUESTS);
        if (Boolean.TRUE.equals(totals.get("overdue")) || jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM alert_consume_failures WHERE created_at<=CURRENT_TIMESTAMP-interval '30 days')",Boolean.class))
            throw new ApiException("ALERT_DELIVERY_OVERDUE","存在超过处置期限的告警事件",HttpStatus.SERVICE_UNAVAILABLE);
    }
    /**
     * 同事务保存唯一生命周期事件和稳定outbox正文。
     * @param alertId 告警生命周期
     * @param hostId 所属主机
     * @param eventType 触发/恢复
     * @param occurredAt 原始业务时间
     * @throws org.springframework.dao.DataAccessException 告警窗口、生命周期或待发意图的数据库操作失败
     * @throws IllegalStateException 稳定生命周期事件无法编码为 JSON
     */
    private void event(UUID alertId,UUID hostId,String eventType,Instant occurredAt) {
        UUID eventId=UUID.randomUUID();
        int inserted=jdbc.update("INSERT INTO alert_events(id,alert_id,host_id,event_type,occurred_at) VALUES (?,?,?,?,?) ON CONFLICT(alert_id,event_type) DO NOTHING",
                eventId,alertId,hostId,eventType,Timestamp.from(occurredAt));
        if (inserted==1) jdbc.update("INSERT INTO alert_outbox(event_id,payload) VALUES (?,?)",eventId,encode(Map.of(
                "eventId",eventId,"alertId",alertId,"hostId",hostId,"eventType",eventType,"occurredAt",occurredAt)));
    }
    /**
     * 解码持久窗口。
     * @param row 当前数据库行
     * @param index 行号
     * @return 当前状态
     * @throws SQLException 数据库字段不可读取
     */
    private AlertEvaluationState state(ResultSet row,int index) throws SQLException {
        AlertEvaluationState state=new AlertEvaluationState(); state.ruleVersion=row.getLong("rule_version"); state.watermark=row.getLong("watermark");
        state.latestEligible=row.getLong("latest_eligible"); state.trigger=new ThresholdWindow(row.getLong("trigger_start"),row.getInt("trigger_count"));
        state.recovery=new ThresholdWindow(row.getLong("recovery_start"),row.getInt("recovery_count"));
        state.activeAlertId=row.getObject("active_alert_id",UUID.class); state.noDataAlertId=row.getObject("no_data_alert_id",UUID.class);
        state.createdAt=row.getTimestamp("created_at").toInstant(); return state;
    }
    /**
     * 编码固定标识符事件，不加入指标观测值。
     * @param payload 稳定事件字段
     * @return JSON正文
     * @throws IllegalStateException 稳定生命周期事件无法编码为 JSON
     */
    private String encode(Map<String,Object> payload) {
        try { return json.writeValueAsString(payload); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Alert event cannot encode",failure); }
    }
}
