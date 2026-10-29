package io.lisops.controlplane.alerts.dto;

/**
 * 消费失败的数据库聚合结果。
 *
 * @param manual 已停止自动重试的事件数量
 * @param oldest 最早消费失败的等待秒数
 */
public record AlertConsumeTotals(long manual, long oldest) {}
