package io.lisops.controlplane.metrics.dto;

import io.lisops.contracts.EntityId;
import io.lisops.foundation.metrics.MetricTypes;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/** 保存指标读取窗口和确认原点的数据合同。 */
public final class MetricQueryTypes {
    /** 工具式数据合同不能实例化。 */
    private MetricQueryTypes() {}

    /**
     * 后台固定系列读取窗，不接受用户表达式。
     * @param hostId 目标主机
     * @param agentId 主机当前探针
     * @param series 固定登记系列
     * @param from 包含起点
     * @param to 不包含终点
     */
    public record ReadWindow(EntityId hostId,EntityId agentId,List<MetricTypes.Series> series,Instant from,Instant to) {}

    /**
     * VM 读回并经 PG CONFIRMED 过滤的逻辑点，不持久化数值副本。
     * @param series 固定目录系列
     * @param collectedAt 采样 UTC 毫秒
     * @param value VM 原始数值
     * @param firstReceivedAt 首次接收时刻
     * @param sampleAgeMs 首次采样年龄
     * @param firstConfirmedAt 首次确认提交时间
     * @param quality 不可变首次质量
     */
    public record ConfirmedPoint(MetricTypes.Series series,long collectedAt,double value,Instant firstReceivedAt,long sampleAgeMs,
                                 Instant firstConfirmedAt,Set<String> quality) {
        /**
         * 确认延迟也计入有效年龄，禁止十分钟后确认的历史点补发实时告警。
         * @return 无补传/时钟异常且首次可查年龄不超过三十秒时为 true
         */
        public boolean realtimeEligible() {
            return quality.equals(Set.of("GOOD")) && firstConfirmedAt!=null
                    && !firstConfirmedAt.isBefore(firstReceivedAt)
                    && sampleAgeMs+Duration.between(firstReceivedAt,firstConfirmedAt).toMillis()<=30000;
        }
    }
}
