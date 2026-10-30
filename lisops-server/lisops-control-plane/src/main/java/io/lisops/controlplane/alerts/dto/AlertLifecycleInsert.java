package io.lisops.controlplane.alerts.dto;

import io.lisops.contracts.EntityId;
import java.time.Instant;

/**
 * 生命周期事件持久化参数，不携带指标原值。
 *
 * @param eventId 稳定事件
 * @param alertId 告警周期
 * @param hostId 授权主机
 * @param eventType 生命周期类型
 * @param occurredAt 原始业务时刻
 */
public record AlertLifecycleInsert(EntityId eventId, EntityId alertId, EntityId hostId, String eventType, Instant occurredAt) {}
