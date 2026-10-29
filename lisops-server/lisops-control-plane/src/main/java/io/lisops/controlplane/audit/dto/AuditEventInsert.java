package io.lisops.controlplane.audit.dto;

import io.lisops.contracts.EntityId;
import java.time.Instant;

/**
 * 持久化完整审计事件，哈希字段永不进入公开查询投影。
 *
 * @param id 新事件标识
 * @param occurredAt 微秒精度时刻
 * @param actorId 审计主体标识
 * @param action 固定动作
 * @param target 安全目标标识
 * @param outcome 固定结果
 * @param traceId 调用追踪标识
 * @param requestId 请求关联标识
 * @param eventHash 原规范顺序内容的SHA256摘要
 */
public record AuditEventInsert(EntityId id, Instant occurredAt, String actorId, String action, String target, String outcome, String traceId, String requestId, String eventHash) {}
