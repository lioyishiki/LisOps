package io.lisops.controlplane.alerts.dto;

import io.lisops.contracts.EntityId;

/**
 * 只允许截止前成功仲裁将待发意图标记完成。
 *
 * @param attemptId 独立尝试身份
 * @param returned Broker返回事实
 * @param confirmed Broker确认事实
 * @param reason 联合仲裁原因
 * @param published 是否确认路由成功
 */
public record AlertPublishCompletion(EntityId attemptId, boolean returned, boolean confirmed, String reason, boolean published) {}
