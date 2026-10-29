package io.lisops.controlplane.alerts.repository;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.mapper.AlertNotificationMapper;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.stereotype.Repository;

/** 协调通知去重、实时接收授权和持久重试；事务由消费者按原边界控制。 */
@Repository
public class AlertNotificationRepository {
    private final SnowflakeIds ids;
    private static final int[] BACKOFF={5,30,120,600};
    private final AlertNotificationMapper mapper;
    /**
     * 绑定通知 SQL 映射。
     * @param mapper 参与消费者事务的 MyBatis 映射
     * @param ids 官方协调的实体雪花发号器
     */
    public AlertNotificationRepository(AlertNotificationMapper mapper,SnowflakeIds ids) { this.ids=ids; this.mapper=mapper; }
    /**
     * 判断事件是否已有持久失败意图。
     * @param eventId 权威事件
     * @return 已存在失败意图时为 true
     */
    public boolean hasFailure(EntityId eventId) { return mapper.hasFailure(eventId); }
    /**
     * 查询权威事件数，供消息身份核验使用。
     * @param eventId 消息事件
     * @return 匹配的权威事件数量
     */
    public long countEvent(EntityId eventId) { return mapper.countEvent(eventId); }
    /**
     * 通知提交后移除对应重试意图。
     * @param eventId 已完成事件
     */
    public void deleteFailure(EntityId eventId) { mapper.deleteFailure(eventId); }
    /**
     * 保存第一次失败的重试意图，重投沿用事件标识。
     * @param eventId 权威事件
     */
    public void defer(EntityId eventId) { mapper.defer(eventId); }
    /**
     * 按原锁顺序租用到期事件，先计次再交付业务。
     * @return 租用的事件；无到期记录时为空
     */
    public EntityId claimRetry() {
        mapper.exhaustRetries();
        var ids=mapper.retryCandidates();
        if (ids.isEmpty()) return null;
        EntityId eventId=ids.getFirst();
        mapper.leaseRetry(eventId);
        return eventId;
    }
    /**
     * 业务事务回滚后在独立事务中保存退避。
     * @param eventId 本次失败事件
     * @throws EmptyResultDataAccessException 失败意图已不存在
     */
    public void retryFailed(EntityId eventId) {
        Integer attempts=mapper.retryAttempts(eventId);
        if (attempts==null) throw new EmptyResultDataAccessException(1);
        int delay=BACKOFF[Math.min(attempts-1,BACKOFF.length-1)];
        mapper.postponeRetry(eventId,delay,attempts>=5);
    }
    /**
     * inbox 和授权用户通知在调用方同一事务内提交。
     * @param eventId 权威生命周期事件
     */
    public void notifyEvent(EntityId eventId) {
        if (mapper.insertInbox(eventId)==0) return;
        var event=mapper.event(eventId);
        for (EntityId user:mapper.authorizedUsers(event.hostId())) mapper.insertNotification(new EntityId(ids.generate()),user,event);
    }
}
