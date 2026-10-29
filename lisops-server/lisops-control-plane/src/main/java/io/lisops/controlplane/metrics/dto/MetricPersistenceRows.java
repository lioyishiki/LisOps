package io.lisops.controlplane.metrics.dto;

import io.lisops.contracts.EntityId;
import java.time.Instant;
import java.util.UUID;

/** 承载指标 SQL 的无值投影，避免持久化映射反向依赖仓储的领域记录。 */
public final class MetricPersistenceRows {
    /** 只提供不可变查询投影。 */
    private MetricPersistenceRows() {}

    /**
     * 投影未决预算统计。
     * @param agentSeries 探针系列数
     * @param fleetSeries 全局系列数
     * @param points 未决身份数
     * @param bytes 元数据预算字节数
     * @param age 最旧未决秒数
     * @param overdue 是否有过期未决身份
     */
    public record BudgetRow(Long agentSeries,Long fleetSeries,Long points,Long bytes,Long age,Boolean overdue) {}

    /**
     * 投影探针缓冲损失代际。
     * @param id 缓冲代际
     * @param sequence 上次提交的损失序号
     */
    public record GenerationRow(UUID id,Long sequence) {}

    /**
     * 投影精确点身份与回执联表，始终不包含指标数值。
     * @param pointKey 精确点键
     * @param seriesKey 系列键
     * @param canonicalLabels 规范标签
     * @param collectedAt 采样毫秒
     * @param contentHash 原始内容摘要
     * @param hostId 绑定主机
     * @param agentId 绑定探针
     * @param recoveryGeneration 首次恢复代际
     * @param credentialVersion 首次凭据版本
     * @param firstReceivedAt 首次接收时间
     * @param firstSampleAgeMs 首次采样年龄
     * @param quality 首次质量集合
     * @param status 当前状态
     * @param reason 固定裁决原因
     * @param storageOutcome 存储结果
     * @param retryUntil 重写截止
     * @param hardDeadline 硬终结期限
     * @param protectUntil 身份保护期限
     * @param firstConfirmedAt 首次确认时刻
     * @param terminalAt 终态时刻
     * @param rowVersion 乐观版本
     * @param reconciliationAttempts 只读对账次数
     * @param dbNow 本次查询的数据库时间
     * @param storageHash 锁定存储编码摘要
     */
    public record ReceiptRow(String pointKey,String seriesKey,String canonicalLabels,Long collectedAt,String contentHash,
            EntityId hostId,EntityId agentId,String recoveryGeneration,Long credentialVersion,Instant firstReceivedAt,Long firstSampleAgeMs,
            String[] quality,String status,String reason,String storageOutcome,Instant retryUntil,Instant hardDeadline,
            Instant protectUntil,Instant firstConfirmedAt,Instant terminalAt,Long rowVersion,Integer reconciliationAttempts,
            Instant dbNow,String storageHash) {}
}
