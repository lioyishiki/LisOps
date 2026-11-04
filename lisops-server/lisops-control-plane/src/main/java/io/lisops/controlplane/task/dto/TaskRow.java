package io.lisops.controlplane.task.dto;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import java.time.Instant;

/** 任务持久化投影，JSON 参数仅在仓储边界解析。 */
public record TaskRow(EntityId id, EntityId hostId, EntityId ownerId, String commandId, String parameters,
                      TaskStatus status, int attempt, long version, int timeoutSeconds, String commandHash,
                      String recoveryGeneration, Instant deadline, boolean requiresManualReview, String reviewReason,
                      boolean cancelRequested, boolean executionReleased, Instant createdAt, Instant updatedAt,
                      EntityId sourcePlanId, Long sourcePlanVersion, EntityId sourceRunId, Instant scheduledAtUtc,
                      EntityId agentId, Long connectionEpoch, String outputHash, int outputBytes, boolean safeRetry,
                      boolean truncated, EntityId retryOfTaskId, Integer retryOfAttempt) {}
