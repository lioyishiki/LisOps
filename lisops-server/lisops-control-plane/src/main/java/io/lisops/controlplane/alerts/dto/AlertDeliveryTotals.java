package io.lisops.controlplane.alerts.dto;

/**
 * 告警发布积压的数据库聚合结果，不包含消息正文。
 *
 * @param events 未发布事件数量
 * @param bytes 未发布载荷总字节
 * @param oldest 最早待发事件的等待秒数
 * @param manual 需要人工处理的数量
 */
public record AlertDeliveryTotals(long events, long bytes, long oldest, long manual) {}
