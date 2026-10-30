package io.lisops.controlplane.alerts.validation;

import io.lisops.controlplane.metrics.dto.MetricQueryTypes;
import java.time.Duration;
import java.time.Instant;

/** 仅允许首次可查时仍属实时的已确认逻辑点推进评估水位。 */
public final class SampleEligibility {
    /** 禁止实例化无状态过滤器。 */
    private SampleEligibility() {}
    /**
     * 额外过滤当前已过旧的点，避免停止评估后补发历史告警。
     * @param point VM与PG确认元数据联接后的逻辑点
     * @param watermark 既有单调水位
     * @param now 当前平台时刻
     * @return 该点能否推进实时窗口
     */
    public static boolean eligible(MetricQueryTypes.ConfirmedPoint point,long watermark,Instant now) {
        if (!point.realtimeEligible()) return false;
        long effectiveAge=point.sampleAgeMs()+Duration.between(point.firstReceivedAt(),point.firstConfirmedAt()).toMillis();
        long currentAge=now.toEpochMilli()-point.collectedAt();
        return point.collectedAt()>watermark && effectiveAge>=0 && effectiveAge<=30000
                && currentAge>=0 && currentAge<=30000;
    }
}
