package io.lisops.controlplane.metrics.service.impl;

import io.lisops.controlplane.metrics.dto.MetricPointTypes;
import io.lisops.controlplane.metrics.integration.VmMetricsClient;
import io.lisops.controlplane.metrics.repository.MetricReceiptRepository;
import io.lisops.controlplane.metrics.validation.MetricPointIdentity;
import io.lisops.foundation.metrics.MetricTypes;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 核对真实存储编码、历史空摘要、毫秒隔离及任一物理异值的严格裁决。 */
class MetricOriginVerifierTest {
    private final MetricPointTypes.SeriesKey series=MetricPointIdentity.series(nextId(),nextId(),
            new MetricTypes.Series("lisops_host_cpu_utilization_percent_v1",Map.of()));
    private final VmMetricsClient vm=mock(VmMetricsClient.class);
    private final MetricOriginVerifier origins=new MetricOriginVerifier(vm);

    /**
     * 高精度 CPU 根据独立存储摘要核对，原值再投影不能代替读回值的直接摘要。
     *
     * @throws Exception 配置 VM 原点读取替身或执行原点核验失败
     */
    @Test void matchesRoundedCpuButRejectsAdditionalStorageChange() throws Exception {
        var receipt=receipt(1000,7.202400800266756);
        when(vm.readForVerification(any())).thenReturn(List.of(raw(1000,7.202400800266)));
        assertThat(origins.verify(receipt)).isEqualTo(MetricOriginVerifier.Outcome.MATCH);
        when(vm.readForVerification(any())).thenReturn(List.of(raw(1000,7.202400800265)));
        assertThat(origins.verify(receipt)).isEqualTo(MetricOriginVerifier.Outcome.CONFLICT);
    }

    /**
     * 同点重复同值可匹配，但不同物理值即便后面又有同值也必须冲突。
     *
     * @throws Exception 配置 VM 原点读取替身或执行原点核验失败
     */
    @Test void neverHidesOneConflictingPhysicalDuplicate() throws Exception {
        var receipt=receipt(1000,7.202400800266756);
        when(vm.readForVerification(any())).thenReturn(List.of(raw(1000,7.202400800266),raw(1000,7.202400800266)));
        assertThat(origins.verify(receipt)).isEqualTo(MetricOriginVerifier.Outcome.MATCH);
        when(vm.readForVerification(any())).thenReturn(List.of(raw(1000,7.202400800266),raw(1000,7.202400800265),raw(1000,7.202400800266)));
        assertThat(origins.verify(receipt)).isEqualTo(MetricOriginVerifier.Outcome.CONFLICT);
    }

    /**
     * 同系列其它毫秒的原点不能证明当前点存在，整批仅执行一次读取。
     *
     * @throws Exception 配置 VM 原点读取替身或执行原点核验失败
     */
    @Test void batchSeparatesExactMillisecondsWithinOneRead() throws Exception {
        var matched=receipt(1000,3);
        var absent=receipt(1001,4);
        when(vm.readForVerification(any())).thenReturn(List.of(raw(1000,3),raw(999,4),raw(1002,4)));
        assertThat(origins.verify(List.of(matched,absent))).containsEntry(matched.point().key(),MetricOriginVerifier.Outcome.MATCH)
                .containsEntry(absent.point().key(),MetricOriginVerifier.Outcome.ABSENT_AT_CHECK);
        verify(vm,times(1)).readForVerification(any());
    }

    /**
     * 历史未知编码不会把真实 CPU 截断误判冲突，异值物理重复仍保留冲突证据。
     *
     * @throws Exception 配置 VM 原点读取替身或执行原点核验失败
     */
    @Test void legacyReceiptRequiresReplayUnlessOriginalHashMatches() throws Exception {
        var legacy=receipt(1000,7.202400800266756);
        when(legacy.storageHash()).thenReturn(null);
        when(vm.readForVerification(any())).thenReturn(List.of(raw(1000,7.202400800266)));
        assertThat(origins.verify(legacy)).isEqualTo(MetricOriginVerifier.Outcome.UNVERIFIABLE_LEGACY);
        when(vm.readForVerification(any())).thenReturn(List.of(raw(1000,7.202400800266756)));
        assertThat(origins.verify(legacy)).isEqualTo(MetricOriginVerifier.Outcome.MATCH);
        when(vm.readForVerification(any())).thenReturn(List.of(raw(1000,7.202400800266),raw(1000,8)));
        assertThat(origins.verify(legacy)).isEqualTo(MetricOriginVerifier.Outcome.CONFLICT);
    }

    /**
     * 极端动态范围引起公共块缩放后，额外丢失的值必须明确冲突。
     *
     * @throws Exception 配置 VM 原点读取替身或执行原点核验失败
     */
    @Test void blockScaleLossCannotBeAcceptedAsScalarEncoding() throws Exception {
        var receipt=receipt(1000,7.202400800266756);
        when(vm.readForVerification(any())).thenReturn(List.of(raw(1000,7.202)));
        assertThat(origins.verify(receipt)).isEqualTo(MetricOriginVerifier.Outcome.CONFLICT);
    }

    /**
     * 只构造核对所需的不可变摘要，不复制接收状态实现。
     * @param timestamp 原始整数毫秒
     * @param measurement 原始全精度观测
     * @return 原始与存储摘要分开的接收投影
     */
    private MetricReceiptRepository.Receipt receipt(long timestamp,double measurement) {
        var point=MetricPointIdentity.point(series,timestamp);
        var receipt=mock(MetricReceiptRepository.Receipt.class);
        when(receipt.point()).thenReturn(point);
        when(receipt.contentHash()).thenReturn(MetricPointIdentity.contentHash(point,measurement));
        when(receipt.storageHash()).thenReturn(MetricPointIdentity.storageHash(point,measurement));
        return receipt;
    }

    /**
     * 构造保持系列与毫秒原样的 VM 物理记录。
     * @param timestamp 原始整数毫秒
     * @param measurement VM 原始导出的数值
     * @return 未经聚合的物理点
     */
    private VmMetricsClient.RawPoint raw(long timestamp,double measurement) { return new VmMetricsClient.RawPoint(series.labels(),timestamp,measurement); }
}
