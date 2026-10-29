package io.lisops.controlplane.alerts.integration;

import io.lisops.controlplane.alerts.repository.AlertOutboxRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 用稳定业务ID和独立attempt有限重投，任何联合确认不明均保留意图。 */
@Component
public class AlertOutboxPublisher {
    private static final Logger LOG=LoggerFactory.getLogger(AlertOutboxPublisher.class);
    private final AlertOutboxRepository outbox;
    private final AlertBroker broker;
    /**
     * 注入持久意图和真实消息发布。
     * @param outbox 租约与attempt仓储
     * @param broker 有序联合仲裁发布器
     */
    public AlertOutboxPublisher(AlertOutboxRepository outbox,AlertBroker broker) { this.outbox=outbox; this.broker=broker; }
    /**
     * 每轮有限发送四条，错误保留原事件等待后续修复。
     * @throws IllegalStateException 发送前发现租约已被替换或尝试已经完成
     */
    @Scheduled(fixedDelay=1000)
    public void publish() {
        try {
            for (int count=0;count<4;count++) {
                var pending=outbox.claim(); if (pending==null) break;
                var outcome=broker.publish(pending,coordinates->outbox.started(pending,coordinates));
                outbox.completed(pending,outcome);
                if (!outcome.published()) LOG.warn("alert publish pending eventId={} attemptId={} reason={}",pending.eventId(),pending.attemptId(),outcome.reason());
            }
        } catch (DataAccessException unavailable) { LOG.warn("alert outbox database unavailable"); }
    }
    /**
     * 只清理超过最短保留窗的已完成记录。
     * @throws org.springframework.dao.DataAccessException 清理已完成的发布、尝试或收件箱记录失败
     */
    @Scheduled(fixedDelay=60000)
    public void cleanup() { outbox.cleanup(); }
}
