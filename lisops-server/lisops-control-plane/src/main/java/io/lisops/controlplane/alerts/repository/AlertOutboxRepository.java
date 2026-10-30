package io.lisops.controlplane.alerts.repository;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertPublishCompletion;
import io.lisops.controlplane.alerts.dto.AlertPublishCoordinates;
import io.lisops.controlplane.alerts.dto.AlertPublishLease;
import io.lisops.controlplane.alerts.dto.AlertPublishStart;
import io.lisops.controlplane.alerts.integration.AlertBroker;
import io.lisops.controlplane.alerts.mapper.AlertOutboxMapper;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import io.lisops.foundation.security.SecuritySecrets;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 对发布意图实施租约、有限重试和每attempt条件回写，迟到结果不能覆盖新attempt。 */
@Repository
public class AlertOutboxRepository {
    private final SnowflakeIds ids;
    private static final int[] BACKOFF={1,2,4,8,16,32,60};
    private final AlertOutboxMapper mapper;
    private final Clock clock;
    /**
     * 注入数据库与平台时钟。
     * @param mapper 事务数据库
     * @param clock 平台时钟
     * @param ids 官方协调的实体雪花发号器
     */
    public AlertOutboxRepository(AlertOutboxMapper mapper,Clock clock,SnowflakeIds ids) { this.ids=ids; this.mapper=mapper; this.clock=clock; }
    /**
     * 抢占最早可发送事件，最多八次自动尝试。
     * @return 租约事件；没有到期记录时为空
     * @throws DataAccessException 发布租约、尝试历史或已完成记录的数据库操作失败
     */
    @Transactional
    public AlertPublishLease claim() {
        mapper.exhaustAttempts();
        mapper.expireAttempts();
        var records=mapper.candidates();
        if (records.isEmpty()) return null;
        var row=records.getFirst();
        var pending=new AlertPublishLease(row.eventId(),new EntityId(ids.generate()),row.attemptNo()+1,row.payload());
        mapper.lease(pending);
        return pending;
    }
    /**
     * 发送前持久化精确通道代际、序号与五秒截止。
     * @param pending 当前租约
     * @param coordinates 本次通道与序号
     * @throws DataAccessException 发布租约、尝试历史或已完成记录的数据库操作失败
     * @throws IllegalStateException 发布租约已被替换、本次尝试已完成，或 SHA-256 摘要算法不可用
     */
    @Transactional
    public void started(AlertPublishLease pending,AlertPublishCoordinates coordinates) {
        var currentRows=mapper.lockCurrent(pending.eventId());
        if (currentRows.isEmpty()) throw new EmptyResultDataAccessException(1);
        var current=currentRows.getFirst();
        if (!pending.attemptId().equals(current)) throw new IllegalStateException("Publish lease replaced");
        Instant now=clock.instant();
        int persisted=mapper.started(new AlertPublishStart(pending,coordinates,SecuritySecrets.sha256(pending.payload()),now,now.plusSeconds(5)));
        if (persisted!=1) throw new IllegalStateException("Publish attempt already completed");
    }
    /**
     * 只有仲裁结果确定无return且ACK才允许published；旧attempt结果仅留历史。
     * @param pending 原发送租约
     * @param outcome 联合仲裁结果
     * @throws DataAccessException 发布租约、尝试历史或已完成记录的数据库操作失败
     */
    @Transactional
    public void completed(AlertPublishLease pending,AlertBroker.Outcome outcome) {
        int recorded=mapper.completeAttempt(new AlertPublishCompletion(pending.attemptId(),outcome.returned(),outcome.confirmed(),outcome.reason(),outcome.published()));
        if (recorded!=1) return;
        if (outcome.published()) {
            mapper.publish(pending);
        } else {
            Integer cycleStart=mapper.cycleStart(pending.eventId());
            if (cycleStart==null) throw new EmptyResultDataAccessException(1);
            int cycleAttempt=pending.attemptNo()-cycleStart;
            int delay=BACKOFF[Math.min(cycleAttempt-1,BACKOFF.length-1)];
            long millis=(long)(delay*1000*ThreadLocalRandom.current().nextDouble(.8,1.2));
            mapper.postpone(pending,outcome.reason(),cycleAttempt>=8,clock.instant().plusMillis(millis));
        }
    }
    /**
     * 回收published七天记录及已完成inbox180天记录；未决意图永不TTL删除。
     * @throws DataAccessException 发布租约、尝试历史或已完成记录的数据库操作失败
     */
    @Transactional
    public void cleanup() {
        mapper.cleanupAttempts();
        mapper.cleanupOutbox();
        mapper.cleanupInbox();
    }
}
