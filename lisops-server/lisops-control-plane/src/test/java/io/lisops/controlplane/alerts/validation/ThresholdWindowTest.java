package io.lisops.controlplane.alerts.validation;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertTypes;
import io.lisops.controlplane.alerts.entity.AlertEvaluationState;
import io.lisops.controlplane.alerts.repository.AlertStateRepository;
import io.lisops.controlplane.metrics.dto.MetricQueryTypes;
import io.lisops.foundation.metrics.MetricTypes;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.*;

/** 验证持续窗口、首可查时效、水位与规则版本隔离的精确边界。 */
class ThresholdWindowTest {
    private final Instant base=Instant.parse("2026-10-27T00:00:00Z");
    /** 第十二点不足三分钟，第十三点恰好满足两个触发条件。 */
    @Test void triggerRequiresThirteenPointsAndThreeMinutes() {
        var window=new ThresholdWindow(0,0); long previous=0;
        for (int index=0;index<13;index++) {
            long collected=base.plusSeconds(index*15L).toEpochMilli(); window=window.advance(collected,previous,true); previous=collected;
            assertThat(window.triggered(collected)).isEqualTo(index==12);
        }
    }
    /** 八个恢复点保持活动，第九个点恰好满两分钟。 */
    @Test void recoveryRequiresNinePointsAndTwoMinutes() {
        var window=new ThresholdWindow(0,0); long previous=0;
        for (int index=0;index<9;index++) {
            long collected=base.plusSeconds(index*15L).toEpochMilli(); window=window.advance(collected,previous,true); previous=collected;
            assertThat(window.recovered(collected)).isEqualTo(index==8);
        }
    }
    /** 三十秒保留连续，三十秒加一毫秒及不满足比较会重置。 */
    @Test void gapsAndFailedComparisonResetContinuity() {
        var current=new ThresholdWindow(base.toEpochMilli(),12);
        assertThat(current.advance(base.plusSeconds(180).toEpochMilli(),base.plusSeconds(150).toEpochMilli(),true).triggered(base.plusSeconds(180).toEpochMilli())).isTrue();
        assertThat(current.advance(base.plusSeconds(180).toEpochMilli()+1,base.plusSeconds(150).toEpochMilli(),true).points()).isEqualTo(1);
        assertThat(current.advance(base.plusSeconds(180).toEpochMilli(),base.plusSeconds(165).toEpochMilli(),false).points()).isZero();
    }
    /** 迟确认、补传、超前及重放都不能推进实时评估。 */
    @Test void eligibilityRejectsLateBackfillClockAndReplay() {
        var realtime=point(base,base.plusSeconds(1),0,Set.of("GOOD"));
        assertThat(SampleEligibility.eligible(realtime,0,base.plusSeconds(1))).isTrue();
        assertThat(SampleEligibility.eligible(realtime,base.toEpochMilli(),base.plusSeconds(1))).isFalse();
        assertThat(SampleEligibility.eligible(point(base,base.plusSeconds(31),0,Set.of("GOOD")),0,base.plusSeconds(31))).isFalse();
        assertThat(SampleEligibility.eligible(point(base,base.plusSeconds(1),30001,Set.of("GOOD")),0,base.plusSeconds(1))).isFalse();
        assertThat(SampleEligibility.eligible(point(base,base.plusSeconds(1),0,Set.of("CLOCK_AHEAD")),0,base.plusSeconds(1))).isFalse();
        assertThat(SampleEligibility.eligible(realtime,0,base.plusSeconds(31))).isFalse();
        assertThat(SampleEligibility.eligible(point(base.plusSeconds(1),base,0,Set.of("GOOD")),0,base)).isFalse();
    }
    /** 规则变更丢弃旧窗口而保留水位和活动周期。 */
    @Test void versionFenceResetsWindowsWithoutRewinding() {
        var state=new AlertEvaluationState(); state.ruleVersion=1; state.watermark=123;
        state.latestEligible=123; state.trigger=new ThresholdWindow(1,12); state.recovery=new ThresholdWindow(1,8); state.activeAlertId=nextId();
        new AlertStateRepository(null,null,null).fence(state,2);
        assertThat(state.ruleVersion).isEqualTo(2); assertThat(state.watermark).isEqualTo(123);
        assertThat(state.trigger.points()).isZero(); assertThat(state.recovery.points()).isZero(); assertThat(state.activeAlertId).isNotNull();
    }
    /** 指纹与维度顺序无关，但规则版本、主机及类型必须隔离。 */
    @Test void fingerprintsAreCanonicalAndVersionScoped() {
        EntityId id=nextId(),host=nextId(),agent=nextId();
        var first=rule(id,host,agent,0); var second=rule(id,host,agent,1);
        assertThat(AlertFingerprint.of(first,AlertTypes.Kind.THRESHOLD)).hasSize(64).isEqualTo(AlertFingerprint.of(first,AlertTypes.Kind.THRESHOLD));
        assertThat(AlertFingerprint.of(first,AlertTypes.Kind.THRESHOLD)).isNotEqualTo(AlertFingerprint.of(second,AlertTypes.Kind.THRESHOLD));
        assertThat(AlertFingerprint.of(first,AlertTypes.Kind.THRESHOLD)).isNotEqualTo(AlertFingerprint.of(first,AlertTypes.Kind.NO_DATA));
    }
    /**
     * 构造只用于边界测试的已确认逻辑点。
     * @param collectedAt 采样时间
     * @param confirmedAt 首次确认时间
     * @param sampleAge 首次发送年龄
     * @param quality 原始质量
     * @return 测试逻辑点
     */
    private MetricQueryTypes.ConfirmedPoint point(Instant collectedAt,Instant confirmedAt,long sampleAge,Set<String> quality) {
        return new MetricQueryTypes.ConfirmedPoint(new MetricTypes.Series("lisops_host_cpu_utilization_percent_v1",Map.of()),collectedAt.toEpochMilli(),90,
                collectedAt,sampleAge,confirmedAt,quality);
    }
    /**
     * 构造不读取任何真实指标值的规则。
     * @param id 规则标识
     * @param host 主机
     * @param agent 探针
     * @param version 规则版本
     * @return 测试规则
     */
    private AlertTypes.Rule rule(EntityId id,EntityId host,EntityId agent,long version) {
        return new AlertTypes.Rule(id,new AlertTypes.RuleRequest(host,agent,"cpu","lisops_host_cpu_utilization_percent_v1",Map.of(),AlertTypes.Operator.GT,80,
                AlertTypes.Operator.LT,60,AlertTypes.Severity.WARNING,true,version),base,base);
    }
}
