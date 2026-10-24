package io.lisops.controlplane.audit;

import java.time.Instant;
import java.util.UUID;

public record AuditEvent(UUID id, Instant occurredAt, String actorId, String action, String target,
                         String outcome, String traceId, String requestId) {}
