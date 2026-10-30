package io.lisops.controlplane.alerts.repository;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertConsumeTotals;
import io.lisops.controlplane.alerts.dto.AlertDeliveryTotals;
import io.lisops.controlplane.alerts.dto.AlertTypes.Event;
import io.lisops.controlplane.alerts.mapper.AlertDeliveryMapper;
import java.util.List;
import org.springframework.stereotype.Repository;

/** 为人工恢复、事件时间线及后台积压观测提供一致的持久化入口。 */
@Repository
public class AlertDeliveryRepository {
    private final AlertDeliveryMapper mapper;

    /**
     * 绑定参与调用方事务的官方 MyBatis 映射。
     *
     * @param mapper 真实投递映射
     */
    public AlertDeliveryRepository(AlertDeliveryMapper mapper) { this.mapper = mapper; }

    /**
     * 读取待授权告警的主机。
     * @param id 告警标识
     * @return 匹配主机；告警不存在时为空列表
     */
    public List<EntityId> hosts(EntityId id) { return mapper.hosts(id); }

    /**
     * 恢复已耗尽的发布尝试。
     * @param id 告警标识
     * @return 实际恢复的原事件标识
     */
    public List<EntityId> retryPublishing(EntityId id) { return mapper.retryPublishing(id); }

    /**
     * 恢复需人工处置的消费尝试。
     * @param id 告警标识
     * @return 实际恢复的原事件标识
     */
    public List<EntityId> retryConsuming(EntityId id) { return mapper.retryConsuming(id); }

    /**
     * 按原稳定顺序读取事件时间线。
     * @param id 告警标识
     * @return 事件元数据列表
     */
    public List<Event> events(EntityId id) { return mapper.events(id); }

    /**
     * 读取未发布事件积压。
     * @return 数量、字节、最长等待和人工处置数量
     */
    public AlertDeliveryTotals publishingTotals() { return mapper.publishingTotals(); }

    /**
     * 读取持久消费失败积压。
     * @return 最长等待和人工处置数量
     */
    public AlertConsumeTotals consumingTotals() { return mapper.consumingTotals(); }
}
