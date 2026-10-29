package io.lisops.controlplane.metrics.validation;

import io.lisops.controlplane.metrics.repository.MetricReceiptRepository;
import io.lisops.controlplane.metrics.validation.MetricQualityPolicy;
import io.lisops.foundation.metrics.MetricCatalog;
import io.lisops.foundation.metrics.MetricTypes;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证精确点身份、版本目录和数值规范边界，不运行业务服务。 */
class MetricPointIdentityTest {
    private final UUID host=UUID.fromString("00000000-0000-0000-0000-000000000011");
    private final UUID agent=UUID.fromString("00000000-0000-0000-0000-000000000022");

    /** 标签顺序与关联字段不改变点身份，同点异值改变内容摘要。 */
    @Test void canonicalIdentitySeparatesPointAndContent() {
        var series=new MetricTypes.Series("lisops_host_disk_used_bytes_v1",Map.of("mount","root"));
        var canonical=MetricPointIdentity.series(host,agent,series);
        assertThat(canonical.labels()).isEqualTo("{\"__name__\":\"lisops_host_disk_used_bytes_v1\",\"agent_id\":\""+agent+"\",\"host_id\":\""+host+"\",\"mount\":\"root\"}");
        var point=MetricPointIdentity.point(canonical,1760000000000L);
        assertThat(MetricPointIdentity.contentHash(point,0)).isEqualTo(MetricPointIdentity.contentHash(point,-0.0));
        assertThat(MetricPointIdentity.contentHash(point,1)).isNotEqualTo(MetricPointIdentity.contentHash(point,2));
        assertThat(point).isEqualTo(MetricPointIdentity.point(canonical,1760000000000L));
        assertThat(point.key()).isNotEqualTo(MetricPointIdentity.point(canonical,1760000000001L).key());
        assertThat(MetricPointIdentity.number(1e20)).isEqualTo("100000000000000000000");
        assertThatThrownBy(()->MetricPointIdentity.number(Double.NaN)).isInstanceOf(IllegalArgumentException.class);
    }

    /** 维度错用、额外宿主标签和自由路径在目录边界被拒绝。 */
    @Test void catalogRejectsDimensionAndMetricInjection() {
        assertThat(MetricCatalog.all()).hasSize(22);
        assertThatThrownBy(()->MetricCatalog.validate(new MetricTypes.Series("lisops_host_cpu_load1_v1",Map.of("mount","root"))))
                .isInstanceOf(IllegalArgumentException.class);
        var crossed=new LinkedHashMap<String,String>(); crossed.put("mount","root"); crossed.put("device","root_device");
        assertThatThrownBy(()->MetricCatalog.validate(new MetricTypes.Series("lisops_host_disk_used_bytes_v1",crossed))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->MetricCatalog.validate(new MetricTypes.Series("lisops_host_network_receive_bytes_total_v1",Map.of("device","eth0/path"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->MetricCatalog.require("sum(rate(foo[5m]))")).isInstanceOf(IllegalArgumentException.class);
    }

    /** raw 保留和未来时间的恰界保持统一，质量异常不会被补成零。 */
    @Test void timestampAndQualityBoundariesRemainExplicit() {
        Instant now=Instant.parse("2026-10-27T00:00:00Z");
        MetricReceiptRepository.validateTimestamp(now.minusSeconds(604800).toEpochMilli(),now);
        assertThatThrownBy(()->MetricReceiptRepository.validateTimestamp(now.minusSeconds(604800).toEpochMilli()-1,now)).isInstanceOf(io.lisops.foundation.http.ApiException.class);
        MetricReceiptRepository.validateTimestamp(now.plusSeconds(120).toEpochMilli(),now);
        assertThatThrownBy(()->MetricReceiptRepository.validateTimestamp(now.plusSeconds(120).toEpochMilli()+1,now)).isInstanceOf(io.lisops.foundation.http.ApiException.class);
        assertThat(MetricQualityPolicy.quality(now.toEpochMilli(),0,now)).containsExactly("GOOD");
        assertThat(MetricQualityPolicy.quality(now.plusMillis(1).toEpochMilli(),0,now)).contains("CLOCK_AHEAD");
        assertThat(MetricQualityPolicy.quality(now.minusSeconds(31).toEpochMilli(),31000,now)).containsExactly("BACKFILL");
    }
}
