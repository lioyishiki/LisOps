package io.lisops.controlplane.alerts.dto;

import io.lisops.contracts.EntityId;
import java.time.Instant;

/**
 * 告警评估窗口的扁平持久化字段，行锁由映射 SQL 持有。
 *
 * @param ruleVersion 当前配置版本
 * @param watermark 已评估水位
 * @param latestEligible 最近有效观测
 * @param triggerStart 触发窗口起点
 * @param triggerCount 触发窗口点数
 * @param recoveryStart 恢复窗口起点
 * @param recoveryCount 恢复窗口点数
 * @param activeAlertId 活动阈值告警
 * @param noDataAlertId 活动无数据告警
 * @param createdAt 窗口首次创建时间
 */
public record AlertEvaluationRow(long ruleVersion, long watermark, long latestEligible, long triggerStart, int triggerCount, long recoveryStart, int recoveryCount, EntityId activeAlertId, EntityId noDataAlertId, Instant createdAt) {}
