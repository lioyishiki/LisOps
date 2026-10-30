package io.lisops.controlplane.metrics.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.metrics.repository.MetricReceiptRepository;
import io.lisops.controlplane.metrics.service.MetricDimensionRegistry;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 固定数据库时钟核验最近七天边界，客户端网络延迟不得读取过期点。 */
class MetricQueryPolicyTest {
    private final Instant now=Instant.parse("2026-10-27T04:00:00Z");
    private final EntityId host=nextId();
    private final EntityId agent=nextId();
    private final MetricDimensionRegistry registry=mock(MetricDimensionRegistry.class);
    private final MetricReceiptRepository receipts=mock(MetricReceiptRepository.class);
    private final MetricQueryPolicy policy=new MetricQueryPolicy(registry,receipts);

    /** 精确边界、轻微网络延迟和五秒恰界均裁到同一次数据库保留边界。 */
    @Test void trimsOnlyTransportJitterAtRetentionBoundary() {
        when(receipts.databaseNow()).thenReturn(now);
        for (long jitter:new long[]{0,1,2000,5000}) {
            var effective=policy.validate(host,query(now.minusSeconds(604800).minusMillis(jitter)));
            assertThat(effective.from()).isEqualTo(now.minusSeconds(604800));
            assertThat(effective.to()).isEqualTo(now);
        }
    }

    /** 超出容差一毫秒应在访问登记及任何数值源之前拒绝。 */
    @Test void rejectsExpiredRangeBeyondTransportTolerance() {
        when(receipts.databaseNow()).thenReturn(now);
        assertThatThrownBy(()->policy.validate(host,query(now.minusSeconds(604805).minusMillis(1))))
                .isInstanceOf(ApiException.class).hasMessageContaining("预算");
        verifyNoInteractions(registry);
    }

    /** 保留范围内的自定义起点不能因为归一化扩大请求窗口。 */
    @Test void leavesRetainedCustomRangeUnchanged() {
        when(receipts.databaseNow()).thenReturn(now);
        var requested=query(now.minusSeconds(3600));
        assertThat(policy.validate(host,requested)).isSameAs(requested);
    }

    /**
     * 创建可返回少于两千桶的七天查询，避免把输出预算失败误当保留边界行为。
     * @param from 原始客户端请求起点
     * @return 一小时聚合的固定单系列查询
     */
    private MetricTypes.Query query(Instant from) {
        return new MetricTypes.Query(agent,List.of(new MetricTypes.Series("lisops_host_cpu_utilization_percent_v1",Map.of())),
                from,now,3600,MetricTypes.Aggregation.AVG);
    }
}
