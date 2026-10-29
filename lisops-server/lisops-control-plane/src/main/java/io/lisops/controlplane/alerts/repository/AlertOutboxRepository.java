package io.lisops.controlplane.alerts.repository;

import io.lisops.controlplane.alerts.integration.AlertBroker;
import io.lisops.foundation.security.SecuritySecrets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 对发布意图实施租约、有限重试和每attempt条件回写，迟到结果不能覆盖新attempt。 */
@Repository
public class AlertOutboxRepository {
    private static final int[] BACKOFF={1,2,4,8,16,32,60};
    private final JdbcTemplate jdbc;
    private final Clock clock;
    /**
     * 注入数据库与平台时钟。
     * @param jdbc 事务数据库
     * @param clock 平台时钟
     */
    public AlertOutboxRepository(JdbcTemplate jdbc,Clock clock) { this.jdbc=jdbc; this.clock=clock; }
    /**
     * 租约中的一次投递。
     * @param eventId 稳定业务事件
     * @param attemptId 独立本次发送
     * @param attemptNo 总尝试次数
     * @param payload 原始不可变正文
     */
    public record Pending(UUID eventId,UUID attemptId,int attemptNo,String payload) {}
    /**
     * 抢占最早可发送事件，最多八次自动尝试。
     * @return 租约事件；没有到期记录时为空
     * @throws org.springframework.dao.DataAccessException 发布租约、尝试历史或已完成记录的数据库操作失败
     */
    @Transactional
    public Pending claim() {
        jdbc.update("UPDATE alert_outbox SET manual_review=true,last_reason='ATTEMPT_EXHAUSTED' WHERE event_id IN (SELECT event_id FROM alert_outbox WHERE published_at IS NULL AND attempt_no-retry_cycle_start>=8 AND NOT manual_review AND lease_until<CURRENT_TIMESTAMP LIMIT 1000)");
        jdbc.update("UPDATE alert_publish_attempts SET completed_at=CURRENT_TIMESTAMP,reason='ATTEMPT_EXPIRED' WHERE id IN (SELECT id FROM alert_publish_attempts WHERE completed_at IS NULL AND deadline<=CURRENT_TIMESTAMP LIMIT 1000)");
        var records=jdbc.queryForList("""
                SELECT event_id,payload,attempt_no FROM alert_outbox
                WHERE published_at IS NULL AND NOT manual_review AND attempt_no-retry_cycle_start<8
                AND next_attempt_at<=CURRENT_TIMESTAMP AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP)
                ORDER BY created_at,event_id FOR UPDATE SKIP LOCKED LIMIT 1
                """);
        if (records.isEmpty()) return null;
        var record=records.getFirst(); UUID eventId=(UUID)record.get("event_id"),attemptId=UUID.randomUUID();
        int number=((Number)record.get("attempt_no")).intValue()+1;
        jdbc.update("UPDATE alert_outbox SET current_attempt=?,attempt_no=?,lease_until=CURRENT_TIMESTAMP+interval '15 seconds' WHERE event_id=?",attemptId,number,eventId);
        return new Pending(eventId,attemptId,number,(String)record.get("payload"));
    }
    /**
     * 发送前持久化精确通道代际、序号与五秒截止。
     * @param pending 当前租约
     * @param coordinates 本次通道与序号
     * @throws org.springframework.dao.DataAccessException 发布租约、尝试历史或已完成记录的数据库操作失败
     * @throws IllegalStateException 发布租约已被替换、本次尝试已完成，或 SHA-256 摘要算法不可用
     */
    @Transactional
    public void started(Pending pending,AlertBroker.Coordinates coordinates) {
        var current=jdbc.queryForObject("SELECT current_attempt FROM alert_outbox WHERE event_id=? AND published_at IS NULL AND lease_until>CURRENT_TIMESTAMP FOR UPDATE",UUID.class,pending.eventId());
        if (!pending.attemptId().equals(current)) throw new IllegalStateException("Publish lease replaced");
        Instant now=clock.instant();
        int persisted=jdbc.update("""
                INSERT INTO alert_publish_attempts(id,event_id,attempt_no,channel_generation,publish_sequence,routing_key,body_hash,started_at,deadline)
                VALUES (?,?,?,?,?,'alert',?,?,?) ON CONFLICT(id) DO UPDATE SET
                channel_generation=EXCLUDED.channel_generation,publish_sequence=EXCLUDED.publish_sequence,
                started_at=EXCLUDED.started_at,deadline=EXCLUDED.deadline
                WHERE alert_publish_attempts.completed_at IS NULL
                """,pending.attemptId(),pending.eventId(),pending.attemptNo(),coordinates.generation(),coordinates.sequence(),
                SecuritySecrets.sha256(pending.payload()),Timestamp.from(now),Timestamp.from(now.plusSeconds(5)));
        if (persisted!=1) throw new IllegalStateException("Publish attempt already completed");
    }
    /**
     * 只有仲裁结果确定无return且ACK才允许published；旧attempt结果仅留历史。
     * @param pending 原发送租约
     * @param outcome 联合仲裁结果
     * @throws org.springframework.dao.DataAccessException 发布租约、尝试历史或已完成记录的数据库操作失败
     */
    @Transactional
    public void completed(Pending pending,AlertBroker.Outcome outcome) {
        int recorded=jdbc.update("UPDATE alert_publish_attempts SET returned=?,confirmed=?,reason=?,completed_at=CURRENT_TIMESTAMP WHERE id=? AND completed_at IS NULL AND (?=false OR deadline>CURRENT_TIMESTAMP)",
                outcome.returned(),outcome.confirmed(),outcome.reason(),pending.attemptId(),outcome.published());
        if (recorded!=1) return;
        if (outcome.published()) {
            jdbc.update("UPDATE alert_outbox SET published_at=CURRENT_TIMESTAMP,lease_until=NULL,last_reason=NULL WHERE event_id=? AND current_attempt=? AND published_at IS NULL AND EXISTS (SELECT 1 FROM alert_publish_attempts a WHERE a.id=current_attempt AND a.confirmed=true AND a.returned=false AND a.reason='ACK_ROUTED')",pending.eventId(),pending.attemptId());
        } else {
            int cycleStart=jdbc.queryForObject("SELECT retry_cycle_start FROM alert_outbox WHERE event_id=?",Integer.class,pending.eventId());
            int cycleAttempt=pending.attemptNo()-cycleStart;
            int delay=BACKOFF[Math.min(cycleAttempt-1,BACKOFF.length-1)];
            long millis=(long)(delay*1000*ThreadLocalRandom.current().nextDouble(.8,1.2));
            jdbc.update("UPDATE alert_outbox SET lease_until=NULL,last_reason=?,manual_review=?,next_attempt_at=? WHERE event_id=? AND current_attempt=? AND published_at IS NULL",
                    outcome.reason(),cycleAttempt>=8,Timestamp.from(clock.instant().plusMillis(millis)),pending.eventId(),pending.attemptId());
        }
    }
    /**
     * 回收published七天记录及已完成inbox180天记录；未决意图永不TTL删除。
     * @throws org.springframework.dao.DataAccessException 发布租约、尝试历史或已完成记录的数据库操作失败
     */
    @Transactional
    public void cleanup() {
        jdbc.update("DELETE FROM alert_publish_attempts WHERE id IN (SELECT a.id FROM alert_publish_attempts a JOIN alert_outbox o ON o.event_id=a.event_id WHERE o.published_at<CURRENT_TIMESTAMP-interval '7 days' ORDER BY a.id LIMIT 1000)");
        jdbc.update("DELETE FROM alert_outbox WHERE event_id IN (SELECT o.event_id FROM alert_outbox o WHERE o.published_at<CURRENT_TIMESTAMP-interval '7 days' AND NOT EXISTS(SELECT 1 FROM alert_publish_attempts a WHERE a.event_id=o.event_id) ORDER BY o.event_id LIMIT 1000)");
        jdbc.update("DELETE FROM alert_consumer_inbox WHERE (consumer_name,event_id) IN (SELECT i.consumer_name,i.event_id FROM alert_consumer_inbox i WHERE i.received_at<CURRENT_TIMESTAMP-interval '180 days' AND NOT EXISTS(SELECT 1 FROM alert_outbox o WHERE o.event_id=i.event_id AND o.published_at IS NULL) AND NOT EXISTS(SELECT 1 FROM alert_consume_failures f WHERE f.event_id=i.event_id) LIMIT 1000)");
    }
}
