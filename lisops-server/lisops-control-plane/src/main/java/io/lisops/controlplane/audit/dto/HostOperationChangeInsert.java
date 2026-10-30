package io.lisops.controlplane.audit.dto;

import io.lisops.contracts.EntityId;

/**
 * 持久化真实变更或拒绝事实，失败目标存在性仍由单条SQL核验。
 *
 * @param id 实际变更标识
 * @param hostId 实际目标主机
 * @param actorId 已认证主体
 * @param action 允许的业务动作
 * @param outcome 固定业务结果
 * @param correlationId 原请求关联
 * @param safeFields 仅含允许标识符的JSON
 */
public record HostOperationChangeInsert(EntityId id, EntityId hostId, EntityId actorId, String action, String outcome, String correlationId, String safeFields) {}
