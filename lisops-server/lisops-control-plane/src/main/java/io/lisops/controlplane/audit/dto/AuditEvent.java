package io.lisops.controlplane.audit.dto;

import io.lisops.contracts.EntityId;
import java.time.Instant;

/**
 * 仅向调用者公开审计事件标识和追踪字段，不包含数据库内部摘要。
 *
 * @param id 审计事件的唯一标识
 * @param occurredAt 平台记录的审计事件发生时刻
 * @param actorId 审计事件的操作主体标识
 * @param action 需要校验或记录的固定动作权限标识
 * @param target 审计目标的固定资源标识，不包含任意业务文本
 * @param outcome 固定审计结果，限定为 SUCCESS、DENIED 或 FAILURE
 * @param traceId 用于关联同一调用链的追踪标识
 * @param requestId 关联此次审计事件的请求标识
 */
public record AuditEvent(EntityId id, Instant occurredAt, String actorId, String action, String target,
                         String outcome, String traceId, String requestId) {}
