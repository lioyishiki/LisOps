package io.lisops.controlplane.metrics.dto;

import io.lisops.contracts.EntityId;
import java.time.Instant;
import java.util.Set;

/** 为指标条件 SQL 提供不可变参数，映射层不依赖业务仓储的内部类型。 */
public final class MetricPersistenceCommands {
    /** 仅保存类型化的 SQL 参数合同。 */
    private MetricPersistenceCommands() {}

    /**
     * CAS 对比的精确回执版本。
     * @param pointKey 精确点键
     * @param firstReceivedAt 首次接收时间
     * @param version 原行版本
     */
    public record Version(String pointKey,Instant firstReceivedAt,long version) {}

    /**
     * 无值最新可用性观测。
     * @param seriesKey 系列键
     * @param collectedAt 采样毫秒
     * @param receivedAt 数据库接收时间
     * @param status AVAILABLE 或 UNAVAILABLE
     * @param reason 不可用原因
     * @param quality 首次质量
     */
    public record Availability(String seriesKey,long collectedAt,Instant receivedAt,String status,String reason,Set<String> quality) {}

    /**
     * 清理终态前必须持久化的无值聚合审计。
     * @param agentId 探针标识
     * @param minute 终态所在分钟
     * @param reason 固定裁决原因
     * @param status 最终状态
     * @param storageOutcome 有界存储结果
     * @param digest 点键和内容摘要的合成摘要
     */
    public record TerminalAudit(EntityId agentId,Instant minute,String reason,String status,String storageOutcome,String digest) {}
}
