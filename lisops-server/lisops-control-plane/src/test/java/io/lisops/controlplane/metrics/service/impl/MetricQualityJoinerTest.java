package io.lisops.controlplane.metrics.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.metrics.dto.MetricPointTypes;
import io.lisops.controlplane.metrics.dto.MetricQueryTypes;
import io.lisops.controlplane.metrics.integration.VmMetricsClient;
import io.lisops.controlplane.metrics.repository.MetricReceiptRepository;
import io.lisops.controlplane.metrics.validation.MetricPointIdentity;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证先确认过滤、再去重、最后聚合和延迟质量规则。 */
class MetricQualityJoinerTest {
    private final MetricTypes.Series series=new MetricTypes.Series("lisops_host_cpu_utilization_percent_v1",Map.of());
    private final EntityId host=nextId();
    private final EntityId agent=nextId();
    private final Instant first=Instant.parse("2026-10-27T00:00:00Z");
    private final MetricPointTypes.SeriesKey canonical=MetricPointIdentity.series(host,agent,series);

    /** 未确认异值物理行不参与数值结果，相同已确认重复只计一次。 */
    @Test void pendingAndOrphanRowsNeverEnterAggregate() {
        var confirmed=receipt(0,10,"CONFIRMED"); var pending=receipt(15000,20,"PENDING");
        var originals=List.of(raw(0,10),raw(0,10),raw(15000,20),raw(15000,99),raw(30000,80));
        var joined=new MetricQualityJoiner().join(series,originals,List.of(confirmed,pending));
        assertThat(joined.points()).hasSize(1); assertThat(joined.unconfirmed()).isEqualTo(2);
        var query=new MetricTypes.Query(agent,List.of(series),first,first.plusSeconds(60),60,MetricTypes.Aggregation.COUNT);
        var chart=MetricQueryServiceImpl.aggregate(joined.points(),query);
        assertThat(chart).hasSize(1); assertThat(chart.getFirst().value()).isEqualTo(1); assertThat(chart.getFirst().logicalPoints()).isEqualTo(1);
    }

    /** 已确认点出现不同原始值必须明确冲突，不能取最后值掩盖。 */
    @Test void confirmedConflictingDuplicateFails() {
        assertThatThrownBy(()->new MetricQualityJoiner().join(series,List.of(raw(0,10),raw(0,11)),List.of(receipt(0,10,"CONFIRMED"))))
                .isInstanceOf(ApiException.class).extracting(failure->((ApiException)failure).code()).isEqualTo("METRIC_STORAGE_CONFLICT");
    }

    /** 真实 CPU 的已确认存储表示可以查询，同毫秒额外异值仍拒绝整个结果。 */
    @Test void confirmedFractionalPointUsesStorageHashAndRetainsConflictDetection() {
        var confirmed=receipt(0,7.202400800266756,"CONFIRMED");
        var joined=new MetricQualityJoiner().join(series,List.of(raw(0,7.202400800266),raw(0,7.202400800266)),List.of(confirmed));
        assertThat(joined.points()).hasSize(1);
        assertThat(joined.points().getFirst().value()).isEqualTo(7.202400800266);
        assertThatThrownBy(()->new MetricQualityJoiner().join(series,List.of(raw(0,7.202400800266),raw(0,7.202400800265)),List.of(confirmed)))
                .isInstanceOf(ApiException.class).extracting(failure->((ApiException)failure).code()).isEqualTo("METRIC_STORAGE_CONFLICT");
    }

    /** 确认延迟使旧点失去实时资格，即使最初采样质量为 GOOD。 */
    @Test void delayedConfirmationAndClockAheadCannotAdvanceRealtime() {
        var onTime=new MetricQueryTypes.ConfirmedPoint(series,first.toEpochMilli(),10,first,0,first.plusSeconds(30),Set.of("GOOD"));
        var delayed=new MetricQueryTypes.ConfirmedPoint(series,first.toEpochMilli(),10,first,0,first.plusMillis(30001),Set.of("GOOD"));
        var ahead=new MetricQueryTypes.ConfirmedPoint(series,first.toEpochMilli(),10,first,0,first,Set.of("CLOCK_AHEAD"));
        assertThat(onTime.realtimeEligible()).isTrue(); assertThat(delayed.realtimeEligible()).isFalse(); assertThat(ahead.realtimeEligible()).isFalse();
    }

    /** 缺口不产生空桶零值，不同聚合统计都基于逻辑点。 */
    @Test void aggregationLeavesHolesAndHonorsOutputBudget() {
        var firstPoint=new MetricQueryTypes.ConfirmedPoint(series,first.toEpochMilli(),10,first,0,first,Set.of("GOOD"));
        var later=new MetricQueryTypes.ConfirmedPoint(series,first.plusSeconds(120).toEpochMilli(),30,first,0,first,Set.of("GOOD"));
        var query=new MetricTypes.Query(agent,List.of(series),first,first.plusSeconds(180),60,MetricTypes.Aggregation.AVG);
        var aggregated=MetricQueryServiceImpl.aggregate(List.of(firstPoint,later),query);
        assertThat(aggregated).extracting(MetricTypes.ChartPoint::value).containsExactly(10.0,30.0);
        assertThat(aggregated).extracting(MetricTypes.ChartPoint::collectedAt).containsExactly(first.toEpochMilli(),first.plusSeconds(120).toEpochMilli());
    }

    /**
     * 构造不包含数值字段的生产接收投影。
     * @param offset 采样时间偏移
     * @param measurement 用于计算测试摘要的原值
     * @param status 接收状态
     * @return 无值元数据
     */
    private MetricReceiptRepository.Receipt receipt(long offset,double measurement,String status) {
        var point=MetricPointIdentity.point(canonical,first.toEpochMilli()+offset);
        return new MetricReceiptRepository.Receipt(point,MetricPointIdentity.contentHash(point,measurement),host,agent,"generation",1,first,0,Set.of("GOOD"),
                status,"FIXTURE","UNKNOWN",first.plusSeconds(600),first.plusSeconds(900),first.plusSeconds(605400),
                status.equals("CONFIRMED") ? first : null,status.equals("PENDING") ? null : first,0,0,first,MetricPointIdentity.storageHash(point,measurement));
    }

    /**
     * 构造 VM 物理原点。
     * @param offset 毫秒偏移
     * @param measurement 原始数值
     * @return VM 记录
     */
    private VmMetricsClient.RawPoint raw(long offset,double measurement) { return new VmMetricsClient.RawPoint(canonical.labels(),first.toEpochMilli()+offset,measurement); }
}
