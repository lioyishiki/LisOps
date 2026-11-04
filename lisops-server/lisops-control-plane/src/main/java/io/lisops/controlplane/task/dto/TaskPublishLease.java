package io.lisops.controlplane.task.dto;

import io.lisops.contracts.EntityId;

/** 当前事件的数据库发布租约，独立attempt与可信代际隔离迟到回调。 */
public record TaskPublishLease(EntityId eventId,EntityId taskId,EntityId attemptId,int attemptNo,
                               String payload,String recoveryGeneration,int retryCycleStart) {}
