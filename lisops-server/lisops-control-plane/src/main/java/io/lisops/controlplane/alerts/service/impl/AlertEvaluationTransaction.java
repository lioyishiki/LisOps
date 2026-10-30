package io.lisops.controlplane.alerts.service.impl;

import io.lisops.controlplane.alerts.dto.AlertTypes;
import io.lisops.controlplane.alerts.entity.AlertEvaluationState;
import io.lisops.controlplane.alerts.repository.AlertRuleRepository;
import io.lisops.controlplane.alerts.repository.AlertStateRepository;
import io.lisops.controlplane.alerts.validation.SampleEligibility;
import io.lisops.controlplane.alerts.validation.ThresholdWindow;
import io.lisops.controlplane.metrics.dto.MetricQueryTypes;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 只在VM读取成功后，以单PG事务推进窗口、生命周期和待发事件。 */
@Component
public class AlertEvaluationTransaction {
    private final AlertRuleRepository rules;
    private final AlertStateRepository states;

    /**
     * 注入规则版本与持久窗口权威。
     * @param rules 当前规则版本
     * @param states 行锁、生命周期与outbox
     */
    public AlertEvaluationTransaction(AlertRuleRepository rules,AlertStateRepository states) { this.rules=rules; this.states=states; }

    /**
     * 提交前重新核对规则版本，只有真实空结果才推进无数据判定。
     * @param expected VM读取前的规则快照
     * @param points 已确认逻辑点
     * @param now 本轮平台时刻
     * @throws io.lisops.foundation.http.ApiException 规则已不存在，或投递容量及未决期限保护拒绝新事件
     * @throws org.springframework.dao.DataAccessException 锁定窗口、读取规则或提交生命周期和待发事件失败
     * @throws IllegalStateException 持久化规则损坏或生命周期事件无法编码
     */
    @Transactional
    public void apply(AlertTypes.Rule expected,List<MetricQueryTypes.ConfirmedPoint> points,Instant now) {
        var state=states.lock(expected.id()); var rule=rules.find(expected.id());
        if (!rule.configuration().enabled() || rule.configuration().version()!=expected.configuration().version()) return;
        if (state.ruleVersion!=rule.configuration().version()) state.watermark=Math.max(state.watermark,rule.updatedAt().toEpochMilli());
        states.fence(state,rule.configuration().version());
        for (var point:points) if (SampleEligibility.eligible(point,state.watermark,now)) advance(rule,state,point);
        long latest=state.latestEligible==0?state.createdAt.toEpochMilli():state.latestEligible;
        if (now.toEpochMilli()-latest>=60000 && state.noDataAlertId==null) state.noDataAlertId=states.trigger(rule,AlertTypes.Kind.NO_DATA,now);
        states.save(rule.id(),state);
    }

    /**
     * 迟滞触发和恢复使用独立窗口；缺数据不能把阈值周期标为已恢复。
     * @param rule 已锁定规则
     * @param state 当前持久窗口
     * @param point 当前新实时点
     * @throws io.lisops.foundation.http.ApiException 规则已不存在，或投递容量及未决期限保护拒绝新事件
     * @throws org.springframework.dao.DataAccessException 锁定窗口、读取规则或提交生命周期和待发事件失败
     * @throws IllegalStateException 持久化规则损坏或生命周期事件无法编码
     */
    private void advance(AlertTypes.Rule rule,AlertEvaluationState state,MetricQueryTypes.ConfirmedPoint point) {
        var configuration=rule.configuration(); long observedAt=point.collectedAt();
        if (state.noDataAlertId!=null) { states.recover(state.noDataAlertId,configuration.hostId(),Instant.ofEpochMilli(observedAt)); state.noDataAlertId=null; }
        state.trigger=state.trigger.advance(observedAt,state.latestEligible,configuration.triggerOperator().matches(point.value(),configuration.triggerThreshold()));
        state.recovery=state.recovery.advance(observedAt,state.latestEligible,configuration.recoveryOperator().matches(point.value(),configuration.recoveryThreshold()));
        state.watermark=observedAt; state.latestEligible=observedAt;
        if (state.activeAlertId==null && state.trigger.triggered(observedAt)) {
            state.activeAlertId=states.trigger(rule,AlertTypes.Kind.THRESHOLD,Instant.ofEpochMilli(observedAt)); state.recovery=new ThresholdWindow(0,0);
        } else if (state.activeAlertId!=null && state.recovery.recovered(observedAt)) {
            states.recover(state.activeAlertId,configuration.hostId(),Instant.ofEpochMilli(observedAt)); state.activeAlertId=null; state.trigger=new ThresholdWindow(0,0);
        }
    }
}
