package io.lisops.controlplane.alerts.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** 以inbox和站内通知共享事务实现逻辑去重；失败转为持久有界重试。 */
@Component
public class AlertNotificationConsumer {
    private static final Logger LOG=LoggerFactory.getLogger(AlertNotificationConsumer.class);
    private static final int[] BACKOFF={5,30,120,600};
    private final AlertBroker broker;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    // 业务消费需要事务数据库和严格消息解码；若增加外部渠道，应拆分独立副作用边界。
    /**
     * 注入消息、数据库、JSON与事务管理。
     * @param broker 原生消息边界
     * @param jdbc 事务数据库
     * @param json JSON编码器
     * @param manager 数据库事务管理
     */
    public AlertNotificationConsumer(AlertBroker broker,JdbcTemplate jdbc,ObjectMapper json,org.springframework.transaction.PlatformTransactionManager manager) {
        this.broker=broker; this.jdbc=jdbc; this.json=json; this.transactions=new TransactionTemplate(manager);
    }
    /** 有界轮询，只有业务提交或持久重试意图提交后才ACK。 */
    @Scheduled(fixedDelay=1000)
    public void consume() {
        try (Channel channel=broker.consumerChannel()) {
            channel.basicQos(16);
            for (int count=0;count<16;count++) {
                GetResponse delivery=channel.basicGet(broker.queue(),false);
                if (delivery==null) break;
                consume(channel,delivery);
            }
        } catch (IOException | TimeoutException | DataAccessException unavailable) {
            LOG.warn("alert consumer unavailable reason={}",unavailable.getClass().getSimpleName());
        }
    }
    /**
     * 通过事件ID重读PG权威，不以消息中自报主机/用户生成通知。
     * @param channel 当前消费通道
     * @param delivery 原始消息
     * @throws IOException 消费确认或消息解码失败
     * @throws org.springframework.dao.DataAccessException 权威事件、站内通知或持久消费重试记录的数据库操作失败
     */
    private void consume(Channel channel,GetResponse delivery) throws IOException {
        UUID eventId;
        try { eventId=eventId(delivery); }
        catch (IllegalArgumentException | com.fasterxml.jackson.core.JsonProcessingException malformed) {
            channel.basicReject(delivery.getEnvelope().getDeliveryTag(),false); LOG.warn("alert invalid message rejected"); return;
        }
        try { transactions.executeWithoutResult(status -> {
            if (!jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM alert_consume_failures WHERE event_id=?)",Boolean.class,eventId)) notifyEvent(eventId);
        }); }
        catch (DataAccessException failure) {
            // PG无法保留重试意图时不ACK；关闭通道让Broker保留未确认投递。
            transactions.executeWithoutResult(status -> defer(eventId));
        }
        channel.basicAck(delivery.getEnvelope().getDeliveryTag(),false);
    }
    /**
     * 最多五次业务消费，退避时刻由PG持久保存，禁止紧循环requeue。
     */
    @Scheduled(fixedDelay=1000)
    public void retry() {
        try {
            for (int count=0;count<16;count++) {
                UUID eventId=transactions.execute(status -> claimRetry());
                if (eventId==null) break;
                try {
                    transactions.executeWithoutResult(status -> {
                        notifyEvent(eventId); jdbc.update("DELETE FROM alert_consume_failures WHERE event_id=?",eventId);
                    });
                } catch (DataAccessException failure) { transactions.executeWithoutResult(status -> retryFailed(eventId)); }
            }
        } catch (DataAccessException unavailable) { LOG.warn("alert retry database unavailable"); }
    }
    /**
     * 按SKIP LOCKED选择一个到期持久重试。
     * @return 已租用事件；无到期记录时为空
     * @throws org.springframework.dao.DataAccessException 权威事件、站内通知或持久消费重试记录的数据库操作失败
     */
    private UUID claimRetry() {
        jdbc.update("UPDATE alert_consume_failures SET manual_review=true,reason='ATTEMPT_EXHAUSTED',updated_at=CURRENT_TIMESTAMP WHERE event_id IN (SELECT event_id FROM alert_consume_failures WHERE NOT manual_review AND attempts>=5 AND next_attempt_at<=CURRENT_TIMESTAMP LIMIT 1000)");
        List<UUID> ids=jdbc.queryForList("SELECT event_id FROM alert_consume_failures WHERE NOT manual_review AND attempts<5 AND next_attempt_at<=CURRENT_TIMESTAMP ORDER BY next_attempt_at FOR UPDATE SKIP LOCKED LIMIT 1",UUID.class);
        if (ids.isEmpty()) return null;
        UUID eventId=ids.getFirst();
        // 在业务执行前计次，进程崩溃也不能把同一失败无限领取。
        jdbc.update("UPDATE alert_consume_failures SET attempts=attempts+1,next_attempt_at=CURRENT_TIMESTAMP+interval '30 seconds',updated_at=CURRENT_TIMESTAMP WHERE event_id=?",eventId);
        return eventId;
    }
    /**
     * 业务事务失败后另行持久保存下一退避；第五次失败只保留人工处置意图。
     * @param eventId 本次消费事件
     * @throws org.springframework.dao.DataAccessException 权威事件、站内通知或持久消费重试记录的数据库操作失败
     */
    private void retryFailed(UUID eventId) {
        Integer attempts=jdbc.queryForObject("SELECT attempts FROM alert_consume_failures WHERE event_id=? FOR UPDATE",Integer.class,eventId);
        int delay=BACKOFF[Math.min(attempts-1,BACKOFF.length-1)];
        jdbc.update("UPDATE alert_consume_failures SET next_attempt_at=CURRENT_TIMESTAMP+(? * interval '1 second'),manual_review=?,updated_at=CURRENT_TIMESTAMP WHERE event_id=?",
                delay,attempts>=5,eventId);
    }
    /**
     * 插入inbox与授权接收者的站内通知，二者不能分裂提交。
     * @param eventId 稳定业务事件
     * @throws org.springframework.dao.DataAccessException 权威事件、站内通知或持久消费重试记录的数据库操作失败
     */
    private void notifyEvent(UUID eventId) {
        int inserted=jdbc.update("INSERT INTO alert_consumer_inbox(consumer_name,event_id) SELECT 'site-notifications',id FROM alert_events WHERE id=? ON CONFLICT DO NOTHING",eventId);
        if (inserted==0) return;
        var event=jdbc.queryForMap("SELECT * FROM alert_events WHERE id=?",eventId);
        var users=jdbc.queryForList("""
                SELECT DISTINCT u.id FROM iam_users u JOIN iam_user_roles ur ON ur.user_id=u.id
                JOIN iam_role_actions ra ON ra.role_id=ur.role_id AND ra.action='alert:read'
                WHERE u.enabled AND u.deleted_at IS NULL AND EXISTS (
                  SELECT 1 FROM host_grants g WHERE g.host_id=? AND g.recovery_generation=u.recovery_generation
                  AND (g.user_id=u.id OR g.role_id IN (SELECT role_id FROM iam_user_roles WHERE user_id=u.id)))
                """,UUID.class,event.get("host_id"));
        for (UUID user:users) jdbc.update("INSERT INTO alert_notifications(id,event_id,user_id,host_id,alert_id,event_type,occurred_at) VALUES (?,?,?,?,?,?,?) ON CONFLICT(event_id,user_id) DO NOTHING",
                UUID.randomUUID(),eventId,user,event.get("host_id"),event.get("alert_id"),event.get("event_type"),event.get("occurred_at"));
    }
    /**
     * 保存第一次业务失败，重投沿用eventId。
     * @param eventId 真实业务事件
     * @throws org.springframework.dao.DataAccessException 权威事件、站内通知或持久消费重试记录的数据库操作失败
     */
    private void defer(UUID eventId) {
        jdbc.update("""
                INSERT INTO alert_consume_failures(event_id,attempts,next_attempt_at,reason) VALUES (?,1,CURRENT_TIMESTAMP+interval '5 seconds','BUSINESS_TRANSACTION_FAILED')
                ON CONFLICT(event_id) DO NOTHING
                """,eventId);
    }
    /**
     * 验证稳定eventId与属性一致，并限制正文。
     * @param delivery Broker消息
     * @return 稳定事件ID
     * @throws IOException JSON读取失败
     * @throws org.springframework.dao.DataAccessException 权威事件、站内通知或持久消费重试记录的数据库操作失败
     * @throws IllegalArgumentException 正文大小、类型、事件标识或消息属性不合法，或事件不在权威表中
     */
    private UUID eventId(GetResponse delivery) throws IOException {
        if (delivery.getBody().length>8192 || !"application/json".equals(delivery.getProps().getContentType())) throw new IllegalArgumentException("Alert message invalid");
        var payload=json.readTree(delivery.getBody()); UUID eventId=UUID.fromString(payload.path("eventId").asText());
        if (!eventId.toString().equals(delivery.getProps().getMessageId())) throw new IllegalArgumentException("Alert message identity invalid");
        if (jdbc.queryForObject("SELECT count(*) FROM alert_events WHERE id=?",Long.class,eventId)!=1) throw new IllegalArgumentException("Alert event not authoritative");
        return eventId;
    }
}
