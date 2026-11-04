package io.lisops.taskworker.execution.dto;

/** 持久收件箱的当前栅栏快照，业务关联保持精确正 BIGINT。 */
public record InboxLease(long eventId, long taskId, String recoveryGeneration, long leaseVersion, int failureCount) {}
