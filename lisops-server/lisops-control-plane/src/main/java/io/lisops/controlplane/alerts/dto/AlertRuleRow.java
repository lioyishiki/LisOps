package io.lisops.controlplane.alerts.dto;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertTypes.Operator;
import io.lisops.controlplane.alerts.dto.AlertTypes.Severity;
import java.time.Instant;

/**
 * 规则表的真实持久化投影，维度仍由仓储按原合同解码。
 *
 * @param id 规则标识
 * @param hostId 主机标识
 * @param agentId 探针标识
 * @param name 规则名称
 * @param metric 指标名称
 * @param dimensions 持久化维度JSON
 * @param triggerOperator 触发比较符
 * @param triggerThreshold 触发阈值
 * @param recoveryOperator 恢复比较符
 * @param recoveryThreshold 恢复阈值
 * @param severity 展示级别
 * @param enabled 是否评估
 * @param version 乐观锁版本
 * @param createdAt 首次创建时间
 * @param updatedAt 最近修改时间
 */
public record AlertRuleRow(EntityId id, EntityId hostId, EntityId agentId, String name, String metric, String dimensions, Operator triggerOperator, double triggerThreshold, Operator recoveryOperator, double recoveryThreshold, Severity severity, boolean enabled, long version, Instant createdAt, Instant updatedAt) {}
