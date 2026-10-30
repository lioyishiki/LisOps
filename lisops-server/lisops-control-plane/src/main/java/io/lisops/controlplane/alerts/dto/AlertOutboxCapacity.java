package io.lisops.controlplane.alerts.dto;



/**
 * 待发容量和最长处置期限的事务内投影。
 *
 * @param events 未发布事件数
 * @param bytes 未发布正文总字节
 * @param overdue 是否存在三十天未决
 */
public record AlertOutboxCapacity(long events, long bytes, boolean overdue) {}
