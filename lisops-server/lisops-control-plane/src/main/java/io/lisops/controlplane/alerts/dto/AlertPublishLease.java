package io.lisops.controlplane.alerts.dto;

import io.lisops.contracts.EntityId;

/**
 * 固定已抢占事件和独立发送尝试，避免发布结果覆盖其他租约。
 *
 * @param eventId 稳定业务事件
 * @param attemptId 独立本次发送
 * @param attemptNo 总尝试次数
 * @param payload 原始不可变正文
 */
public record AlertPublishLease(EntityId eventId, EntityId attemptId, int attemptNo, String payload) {}
