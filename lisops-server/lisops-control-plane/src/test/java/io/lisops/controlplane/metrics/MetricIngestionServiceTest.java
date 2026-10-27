package io.lisops.controlplane.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.lisops.foundation.metrics.MetricTypes;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** 单元测试只验证混批裁决编排，真实 VM 原点确认由独立 PG/VM 集成覆盖。 */
class MetricIngestionServiceTest {
    /** 业务非法点逐点拒绝，不能阻止合法已确认点重放其真实持久终态。 */
    @Test void rejectsBusinessInvalidPointsWithoutRejectingConfirmedReplayInSameBatch() {
        var identities=mock(MetricIdentityGuard.class);
        var receipts=mock(MetricReceiptRepository.class);
        var vm=mock(VmMetricsClient.class);
        var origins=mock(MetricOriginVerifier.class);
        var service=new MetricIngestionService(identities,receipts,vm,origins);
        Instant now=Instant.parse("2026-10-27T04:00:00Z");
        when(receipts.databaseNow()).thenReturn(now);
        var confirmed=mock(MetricReceiptRepository.Receipt.class);
        when(confirmed.status()).thenReturn("CONFIRMED");
        when(confirmed.reason()).thenReturn("CONFIRMED");
        when(receipts.reserve(any())).thenReturn(confirmed);
        var unknown=sample("lisops_not_in_catalog_v1",25,now);
        var valid=sample("lisops_host_cpu_utilization_percent_v1",25,now);
        var outside=sample("lisops_host_cpu_utilization_percent_v1",101,now);
        var request=new MetricTypes.Ingest(UUID.randomUUID(),UUID.randomUUID(),1,"fixture","fixture",1,"a".repeat(43),List.of(unknown,valid,outside));

        var acknowledgement=service.ingest(request);

        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::sampleId)
                .containsExactly(unknown.sampleId(),valid.sampleId(),outside.sampleId());
        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::status)
                .containsExactly(MetricTypes.AckStatus.REJECTED,MetricTypes.AckStatus.STORED,MetricTypes.AckStatus.REJECTED);
        verify(receipts,times(1)).reserve(any());
        verify(receipts).auditInput(eq(request.agentId()),eq(unknown.sampleId()),eq("METRIC_INPUT_INVALID"));
        verify(receipts).auditInput(eq(request.agentId()),eq(outside.sampleId()),eq("METRIC_INPUT_INVALID"));
        verifyNoInteractions(vm,origins);
    }

    /**
     * 构造固定目录或明确未知目录的结构合法观测。
     * @param metric 目录名
     * @param measurement 业务数值
     * @param now 固定测试时钟
     * @return 类型完整的外部采样
     */
    private static MetricTypes.Sample sample(String metric,double measurement,Instant now) {
        return new MetricTypes.Sample(UUID.randomUUID(),metric,Map.of(),now.toEpochMilli()-1000,measurement,1000,MetricTypes.Availability.AVAILABLE,null);
    }
}
