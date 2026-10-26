package io.lisops.controlplane.audit;

import java.time.Instant;
import java.util.UUID;

/** 仅向调用者公开审计事件标识和追踪字段，不包含数据库内部摘要。 */
public record AuditEvent(UUID id, Instant occurredAt, String actorId, String action, String target,
                         String outcome, String traceId, String requestId) {}
