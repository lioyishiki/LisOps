package io.lisops.controlplane.alerts.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertEvaluationRow;
import io.lisops.controlplane.alerts.dto.AlertLifecycleInsert;
import io.lisops.controlplane.alerts.dto.AlertTriggerInsert;
import io.lisops.controlplane.alerts.dto.AlertTypes;
import io.lisops.controlplane.alerts.entity.AlertEvaluationState;
import io.lisops.controlplane.alerts.mapper.AlertStateMapper;
import io.lisops.controlplane.alerts.validation.AlertFingerprint;
import io.lisops.controlplane.alerts.validation.ThresholdWindow;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.time.Instant;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;

/** 以数据库行锁序列化窗口、告警生命周期及outbox写入。 */
@Repository
public class AlertStateRepository {
    private final SnowflakeIds ids;
    private final AlertStateMapper mapper;
    private final ObjectMapper json;
    /**
     * 注入事务数据库与事件JSON编码。
     * @param mapper 当前事务数据库
     * @param json JSON编码
     * @param ids 官方协调的实体雪花发号器
     */
    public AlertStateRepository(AlertStateMapper mapper,ObjectMapper json,SnowflakeIds ids) { this.ids=ids; this.mapper=mapper; this.json=json; }

    /**
     * 锁定规则和窗口，防止编辑配置及双评估者交错提交。
     * @param ruleId 规则标识
     * @return 当前持久窗口
     * @throws DataAccessException 告警窗口、生命周期或待发意图的数据库操作失败
     */
    public AlertEvaluationState lock(EntityId ruleId) {
        if (mapper.lockRule(ruleId)==null) throw new EmptyResultDataAccessException(1);
        var row=mapper.lockState(ruleId);
        if (row==null) throw new EmptyResultDataAccessException(1);
        return state(row);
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
     * @throws DataAccessException 告警窗口、生命周期或待发意图的数据库操作失败
     */
    public void save(EntityId ruleId,AlertEvaluationState state) {
        mapper.save(ruleId,state);
    }
    /**
     * 建立一个新的告警周期并写唯一触发事件。
     * @param rule 当前规则
     * @param kind 阈值/无数据
     * @param occurredAt 业务发生时间
     * @return 新告警周期标识
     * @throws DataAccessException 告警窗口、生命周期或待发意图的数据库操作失败
     * @throws ApiException 待发容量达到保护阈值，或存在超过三十天的未决投递
     * @throws IllegalStateException 稳定生命周期事件无法编码为 JSON
     */
    public EntityId trigger(AlertTypes.Rule rule,AlertTypes.Kind kind,Instant occurredAt) {
        assertCapacity(); EntityId id=new EntityId(ids.generate()); var configuration=rule.configuration();
        mapper.trigger(new AlertTriggerInsert(id,rule,kind,occurredAt,AlertFingerprint.of(rule,kind),
                kind==AlertTypes.Kind.NO_DATA?"NO_DATA_60S":"THRESHOLD_180S"));
        event(id,configuration.hostId(),"TRIGGERED",occurredAt); return id;
    }
    /**
     * 仅在真实恢复条件成立时结束周期，并写一次恢复事件。
     * @param alertId 当前活动告警
     * @param hostId 所属主机
     * @param occurredAt 恢复观测时间
     * @throws DataAccessException 告警窗口、生命周期或待发意图的数据库操作失败
     * @throws ApiException 待发容量达到保护阈值，或存在超过三十天的未决投递
     * @throws IllegalStateException 稳定生命周期事件无法编码为 JSON
     */
    public void recover(EntityId alertId,EntityId hostId,Instant occurredAt) {
        assertCapacity();
        if (mapper.recover(alertId,occurredAt)==1)
            event(alertId,hostId,"RECOVERED",occurredAt);
    }
    /**
     * 对待发容量施加事务级互斥，拒绝新事件而保留已有意图。
     * @throws DataAccessException 告警窗口、生命周期或待发意图的数据库操作失败
     * @throws ApiException 待发容量达到保护阈值，或存在超过三十天的未决投递
     */
    private void assertCapacity() {
        mapper.lockCapacity();
        var totals=mapper.capacity();
        if (totals.events()>=42500 || totals.bytes()>=228170137)
            throw new ApiException("ALERT_OUTBOX_BACKPRESSURE","告警事件待发容量达到保护阈值",HttpStatus.TOO_MANY_REQUESTS);
        if (totals.overdue() || mapper.overdueConsumption())
            throw new ApiException("ALERT_DELIVERY_OVERDUE","存在超过处置期限的告警事件",HttpStatus.SERVICE_UNAVAILABLE);
    }
    /**
     * 同事务保存唯一生命周期事件和稳定outbox正文。
     * @param alertId 告警生命周期
     * @param hostId 所属主机
     * @param eventType 触发/恢复
     * @param occurredAt 原始业务时间
     * @throws DataAccessException 告警窗口、生命周期或待发意图的数据库操作失败
     * @throws IllegalStateException 稳定生命周期事件无法编码为 JSON
     */
    private void event(EntityId alertId,EntityId hostId,String eventType,Instant occurredAt) {
        EntityId eventId=new EntityId(ids.generate());
        int inserted=mapper.insertEvent(new AlertLifecycleInsert(eventId,alertId,hostId,eventType,occurredAt));
        if (inserted==1) mapper.insertOutbox(eventId,encode(Map.of(
                "eventId",eventId,"alertId",alertId,"hostId",hostId,"eventType",eventType,"occurredAt",occurredAt)));
    }
    /**
     * 从 MyBatis 行投影恢复连续窗口和活动周期。
     * @param row 真实持久化窗口
     * @return 评估期间可修改的窗口状态
     */
    private AlertEvaluationState state(AlertEvaluationRow row) {
        AlertEvaluationState state=new AlertEvaluationState(); state.ruleVersion=row.ruleVersion(); state.watermark=row.watermark();
        state.latestEligible=row.latestEligible(); state.trigger=new ThresholdWindow(row.triggerStart(),row.triggerCount());
        state.recovery=new ThresholdWindow(row.recoveryStart(),row.recoveryCount());
        state.activeAlertId=row.activeAlertId(); state.noDataAlertId=row.noDataAlertId(); state.createdAt=row.createdAt();
        return state;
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
