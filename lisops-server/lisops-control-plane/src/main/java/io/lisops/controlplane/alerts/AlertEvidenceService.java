package io.lisops.controlplane.alerts;

import io.lisops.foundation.metrics.MetricTypes;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 把告警时间线与VM受控复查窗口关联，PG仅返回规则配置与事件元数据。 */
@Service
public class AlertEvidenceService {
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
    public AlertEvidenceService(AlertQueryService alerts,AlertRuleRepository rules,JdbcTemplate jdbc,Clock clock) {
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
    /**
     * 唯一业务事件时间线。
     * @param eventId 稳定事件
     * @param eventType 触发/恢复
     * @param occurredAt 原始业务时刻
     */
    public record Event(UUID eventId,String eventType,Instant occurredAt) {}
    /**
     * 详情不含PG指标值，metricQuery必须继续通过VM授权入口执行。
     * @param alertId 告警生命周期
     * @param ruleVersion 触发版本
     * @param ruleAtTrigger 历史规则
     * @param windowStart 复查起点
     * @param windowEnd 复查终点
     * @param source 唯一指标来源
     * @param rawAvailable 是否仍在七天原始窗内
     * @param metricQuery 受控查询，过期时为空
     * @param events 真实业务时间线
     */
    public record Detail(UUID alertId,long ruleVersion,AlertTypes.Rule ruleAtTrigger,Instant windowStart,Instant windowEnd,
            String source,boolean rawAvailable,MetricTypes.Query metricQuery,List<Event> events) {}
}
