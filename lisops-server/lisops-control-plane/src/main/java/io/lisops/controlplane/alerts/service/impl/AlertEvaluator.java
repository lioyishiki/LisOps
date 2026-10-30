package io.lisops.controlplane.alerts.service.impl;

import io.lisops.controlplane.alerts.dto.AlertTypes;
import io.lisops.controlplane.alerts.repository.AlertRuleRepository;
import io.lisops.controlplane.metrics.dto.MetricQueryTypes;
import io.lisops.controlplane.metrics.service.MetricQueryService;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 从VM已确认逻辑点驱动持久连续窗口，拒绝旧点、补传及历史通知。 */
@Component
public class AlertEvaluator {
    private static final Logger LOG=LoggerFactory.getLogger(AlertEvaluator.class);
    private final AlertRuleRepository rules;
    private final MetricQueryService metrics;
    private final AlertEvaluationTransaction evaluation;
    private final Clock clock;
    /**
     * 注入规则、持久状态、VM查询、事务与时钟。
     * @param rules 启用规则来源
     * @param metrics 确认点来源
     * @param evaluation 窗口与outbox共享事务
     * @param clock 可替换平台时钟
     */
    public AlertEvaluator(AlertRuleRepository rules,MetricQueryService metrics,AlertEvaluationTransaction evaluation,Clock clock) {
        this.rules=rules; this.metrics=metrics; this.evaluation=evaluation; this.clock=clock;
    }
    /**
     * 每五秒扫描有界规则集合；来源查询失败单独记录，不伪造成采集NO_DATA或恢复。
     * @throws org.springframework.dao.DataAccessException 读取启用规则失败，或单规则评估的数据库操作失败
     * @throws IllegalStateException 持久化规则损坏或生命周期事件无法编码
     */
    @Scheduled(fixedDelay=5000)
    public void evaluate() {
        for (var rule:rules.enabled()) {
            try { evaluate(rule); }
            catch (ApiException unavailable) { LOG.warn("alert evaluation source unavailable ruleId={} reason={}",rule.id(),unavailable.code()); }
            catch (DataAccessException unavailable) { LOG.warn("alert evaluation database unavailable ruleId={}",rule.id()); }
        }
    }
    /**
     * 在锁外读取VM，在提交时重新核对规则版本。
     * @param rule 本轮规则快照
     * @throws org.springframework.dao.DataAccessException 读取启用规则失败，或单规则评估的数据库操作失败
     * @throws IllegalStateException 持久化规则损坏或生命周期事件无法编码
     * @throws io.lisops.foundation.http.ApiException 指标来源不可用、规则已不存在，或投递容量及未决期限保护拒绝新事件
     */
    public void evaluate(AlertTypes.Rule rule) {
        Instant now=clock.instant(); var configuration=rule.configuration();
        var window=new MetricQueryTypes.ReadWindow(configuration.hostId(),configuration.agentId(),
                List.of(new MetricTypes.Series(configuration.metric(),configuration.dimensions())),now.minusSeconds(240),now.plusMillis(1));
        List<MetricQueryTypes.ConfirmedPoint> confirmed=metrics.confirmed(window);
        var ordered=confirmed.stream().sorted(Comparator.comparingLong(MetricQueryTypes.ConfirmedPoint::collectedAt)).toList();
        evaluation.apply(rule,ordered,now);
    }
}
