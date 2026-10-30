package io.lisops.controlplane.evidence.dto;

import io.lisops.contracts.EntityId;
import java.time.Instant;

/**
 * 查询实际业务及拒绝变更的持久化投影。
 *
 * @param id 实际变更标识
 * @param actorId 真实执行者
 * @param action 实际动作
 * @param outcome 实际结果
 * @param correlationId 原关联标识
 * @param safeFields 允许字段JSON
 * @param occurredAt 业务发生时间
 * @param receivedAt 平台接收时间
 */
public record DiagnosticChangeRow(EntityId id, EntityId actorId, String action, String outcome, String correlationId, String safeFields, Instant occurredAt, Instant receivedAt) {}
