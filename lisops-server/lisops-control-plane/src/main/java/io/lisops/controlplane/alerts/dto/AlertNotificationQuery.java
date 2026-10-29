package io.lisops.controlplane.alerts.dto;

import java.util.Set;
import java.util.UUID;

/**
 * 冻结用户与主机双重约束的通知分页参数。
 *
 * @param userId 当前用户
 * @param hosts 当前可见主机
 * @param size 页大小
 * @param offset 页偏移
 */
public record AlertNotificationQuery(UUID userId, Set<UUID> hosts, int size, long offset) {}
