package io.lisops.controlplane.task.dto;

import io.lisops.contracts.EntityId;
import java.time.Instant;
import java.util.Map;

/** 已通过有限审批的定时来源；任务服务仍复验真实 owner、主机及可信代际。 */
public record ScheduledTaskIntent(EntityId ownerId, EntityId hostId, String commandId,
                                  Map<String,Object> parameters, int timeoutSeconds, String approvalHash,
                                  String recoveryGeneration, EntityId sourcePlanId, long sourcePlanVersion,
                                  Instant scheduledAtUtc, EntityId sourceRunId) {}
