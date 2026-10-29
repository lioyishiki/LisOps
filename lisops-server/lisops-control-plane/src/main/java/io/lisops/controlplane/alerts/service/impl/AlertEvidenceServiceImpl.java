package io.lisops.controlplane.alerts.service.impl;

import io.lisops.controlplane.alerts.dto.AlertTypes.Detail;
import io.lisops.controlplane.alerts.dto.AlertTypes.Event;
import io.lisops.controlplane.alerts.repository.AlertRuleRepository;
import io.lisops.controlplane.alerts.service.AlertEvidenceService;
import io.lisops.controlplane.alerts.service.AlertQueryService;
import io.lisops.foundation.metrics.MetricTypes;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 把告警时间线与VM受控复查窗口关联，PG仅返回规则配置与事件元数据。 */
@Service("alertEvidenceService")
public class AlertEvidenceServiceImpl implements AlertEvidenceService {
    private final AlertQueryService alerts;
    private final AlertRuleRepository rules;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    /**
     * 注入已授权详情、规则版本、时间线和窗口时钟。
     * @param alerts 告警授权查询
     * @param rules 不可变规则版本
     * @param jdbc 时间线数据
     * @param clock 平台时钟
     */
    public AlertEvidenceServiceImpl(AlertQueryService alerts,AlertRuleRepository rules,JdbcTemplate jdbc,Clock clock) {
        this.alerts=alerts; this.rules=rules; this.jdbc=jdbc; this.clock=clock;
    }
    /**
     * 为当前有权读取的告警生成固定series的有界VM查询建议。
     * @param id 告警生命周期
     * @return 时间线、触发规则与可用原始指标窗口
     * @throws io.lisops.foundation.http.ApiException 当前告警读取动作或主机授权无效，或指定告警不存在
     * @throws org.springframework.dao.DataAccessException 读取当前授权、历史规则或事件时间线失败
     * @throws IllegalStateException 告警触发时的持久化规则快照无法解码
     */
    @Transactional(readOnly=true)
    public Detail detail(UUID id) {
        var alert=alerts.find(id); var rule=rules.revision(alert.ruleId(),alert.ruleVersion());
        Instant from=alert.startedAt().minusSeconds(180),to=alert.resolvedAt()==null?clock.instant():alert.resolvedAt().plusSeconds(15);
        if (to.isBefore(from.plusSeconds(15))) to=from.plusSeconds(15);
        boolean available=!from.isBefore(clock.instant().minusSeconds(604800)) && !to.isAfter(clock.instant().plusSeconds(120));
        var configuration=rule.configuration();
        int step=Math.max(15,(int)Math.ceil((to.getEpochSecond()-from.getEpochSecond())/2000.0/15)*15);
        MetricTypes.Query query=available?new MetricTypes.Query(configuration.agentId(),List.of(new MetricTypes.Series(configuration.metric(),configuration.dimensions())),from,to,Math.min(3600,step),MetricTypes.Aggregation.AVG):null;
        var events=jdbc.query("SELECT id,event_type,occurred_at FROM alert_events WHERE alert_id=? ORDER BY occurred_at,id",
                (row,index)->new Event(row.getObject("id",UUID.class),row.getString("event_type"),row.getTimestamp("occurred_at").toInstant()),id);
        return new Detail(id,alert.ruleVersion(),rule,from,to,"VICTORIAMETRICS_CONFIRMED",available,query,events);
    }

}
