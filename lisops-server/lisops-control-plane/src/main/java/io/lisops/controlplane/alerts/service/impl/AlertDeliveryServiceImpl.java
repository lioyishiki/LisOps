package io.lisops.controlplane.alerts.service.impl;

import io.lisops.controlplane.alerts.dto.AlertTypes.RetryResult;
import io.lisops.controlplane.alerts.repository.AlertRuleRepository;
import io.lisops.controlplane.alerts.service.AlertDeliveryService;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.identity.service.SecurityAccess;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 仅对授权主机已停止自动重试的事件开放人工恢复，保留原事件及发布历史。 */
@Service("alertDeliveryService")
public class AlertDeliveryServiceImpl implements AlertDeliveryService {
    private final JdbcTemplate jdbc;
    private final SecurityAccess access;
    private final AuditWriter audit;

    /**
     * 注入事务事实、当前权限与同事务处置审计。
     * @param jdbc 投递数据库
     * @param access 当前请求授权
     * @param audit 人工处置审计
     */
    public AlertDeliveryServiceImpl(JdbcTemplate jdbc,SecurityAccess access,AuditWriter audit) {
        this.jdbc=jdbc; this.access=access; this.audit=audit;
    }

    /**
     * 保留原eventId和payload，为已耗尽项开启新一轮有限尝试；活跃租约不被抢占。
     * @param alertId 当前告警周期
     * @return 本次恢复的发布和消费事件数，重复恢复为零
     * @throws io.lisops.foundation.http.ApiException 当前告警写动作或主机授权无效，或指定告警不存在
     * @throws org.springframework.dao.DataAccessException 人工恢复投递或处置审计的数据库操作失败
     */
    @Transactional
    public RetryResult retry(UUID alertId) {
        access.requireAction("alert:write");
        var hosts=jdbc.queryForList("SELECT host_id FROM alerts WHERE id=?",UUID.class,alertId);
        if (hosts.isEmpty()) throw AlertRuleRepository.missing();
        access.requireHost(hosts.getFirst());
        List<UUID> publishing=jdbc.queryForList("""
                UPDATE alert_outbox SET manual_review=false,retry_cycle_start=attempt_no,next_attempt_at=CURRENT_TIMESTAMP,
                lease_until=NULL,last_reason='MANUAL_RETRY' WHERE event_id IN (SELECT id FROM alert_events WHERE alert_id=?)
                AND published_at IS NULL AND manual_review AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP)
                RETURNING event_id
                """,UUID.class,alertId);
        List<UUID> consuming=jdbc.queryForList("""
                UPDATE alert_consume_failures SET manual_review=false,attempts=0,next_attempt_at=CURRENT_TIMESTAMP,
                reason='MANUAL_RETRY',updated_at=CURRENT_TIMESTAMP
                WHERE event_id IN (SELECT id FROM alert_events WHERE alert_id=?) AND manual_review RETURNING event_id
                """,UUID.class,alertId);
        publishing.forEach(this::auditRetry); consuming.forEach(this::auditRetry);
        return new RetryResult(alertId,publishing.size(),consuming.size());
    }

    /**
     * 固定审计只保留操作者、动作和原事件标识，不允许修改消息正文。
     * @param eventId 被恢复的稳定事件
     * @throws io.lisops.foundation.http.ApiException 当前会话无法重新通过权威身份校验
     * @throws org.springframework.dao.DataAccessException 人工恢复投递或处置审计的数据库操作失败
     */
    private void auditRetry(UUID eventId) { audit.event(access.current().userId().toString(),"alert:delivery-retry",eventId.toString(),"SUCCESS"); }

}
