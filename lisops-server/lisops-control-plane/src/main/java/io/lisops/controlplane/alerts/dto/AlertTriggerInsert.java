package io.lisops.controlplane.alerts.dto;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertTypes.Kind;
import io.lisops.controlplane.alerts.dto.AlertTypes.Rule;
import java.time.Instant;

/**
 * 封装同事务写入的告警生命周期字段。
 *
 * @param id 新告警周期
 * @param rule 当前规则
 * @param kind 告警种类
 * @param occurredAt 业务触发时刻
 * @param fingerprint 稳定series指纹
 * @param reason 原始触发原因码
 */
public record AlertTriggerInsert(EntityId id, Rule rule, Kind kind, Instant occurredAt, String fingerprint, String reason) {}
