package io.lisops.controlplane.alerts.dto;

import io.lisops.contracts.EntityId;

/**
 * 领取发布租约时读取的真实待发字段。
 *
 * @param eventId 稳定事件
 * @param payload 不可变正文
 * @param attemptNo 已尝试次数
 */
public record AlertOutboxRow(EntityId eventId, String payload, int attemptNo) {}
