package io.lisops.controlplane.alerts.dto;

import io.lisops.controlplane.alerts.integration.AlertBroker.Coordinates;
import io.lisops.controlplane.alerts.repository.AlertOutboxRepository.Pending;
import java.time.Instant;

/**
 * 发送前持久化的独立尝试身份和截止时间。
 *
 * @param pending 当前租约
 * @param coordinates 精确通道及序号
 * @param bodyHash 正文摘要
 * @param startedAt 开始时刻
 * @param deadline 五秒截止
 */
public record AlertPublishStart(Pending pending, Coordinates coordinates, String bodyHash, Instant startedAt, Instant deadline) {}
