package io.lisops.controlplane.alerts.dto;

import io.lisops.contracts.EntityId;
import java.time.Instant;

/**
 * 站内通知只使用权威事件表中的来源字段。
 *
 * @param eventId 权威事件标识
 * @param hostId 事件所属主机
 * @param alertId 告警周期
 * @param eventType 生命周期类型
 * @param occurredAt 原始业务时刻
 */
public record AlertNotificationEvent(EntityId eventId, EntityId hostId, EntityId alertId, String eventType, Instant occurredAt) {}
