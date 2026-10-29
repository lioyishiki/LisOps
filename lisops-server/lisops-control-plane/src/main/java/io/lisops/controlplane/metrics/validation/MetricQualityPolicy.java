package io.lisops.controlplane.metrics.validation;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;

/** 持有指标质量计算规则，使接收台账无需反向依赖入库编排服务。 */
public final class MetricQualityPolicy {
    /** 禁止实例化无状态的质量规则。 */
    private MetricQualityPolicy() {}

    /**
     * 使用真正首次接收时刻计算质量，避免独立查询与入库之间的边界偏差。
     *
     * @param collectedAt 采样 UTC 毫秒
     * @param sampleAgeMs 单调采样年龄
     * @param received 数据库首次接收时刻
     * @return 固定质量集合
     */
    public static Set<String> quality(long collectedAt,long sampleAgeMs,Instant received) {
        Set<String> quality=new LinkedHashSet<>();
        long estimated=received.toEpochMilli()-sampleAgeMs-collectedAt;
        if (Math.abs(estimated)>120000) quality.add("CLOCK_SKEW");
        if (collectedAt>received.toEpochMilli()) quality.add("CLOCK_AHEAD");
        if (sampleAgeMs>30000) quality.add("BACKFILL");
        if (quality.isEmpty()) quality.add("GOOD");
        return Set.copyOf(quality);
    }
}
