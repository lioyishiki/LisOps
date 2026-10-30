package io.lisops.controlplane.metrics.validation;

import io.lisops.controlplane.metrics.validation.MetricPointIdentity;
import io.lisops.foundation.metrics.MetricTypes;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 固定真实 VM 原始导出语料，保护单值转换和原始全精度冲突摘要。 */
class VmValueIdentityTest {
    /** CPU、多次乘百的截断、邻近整数和极小值均按锁定版本逐位核对。 */
    @Test void reproducesPinnedVmScalarEncodingWithoutDecimalRounding() {
        assertThat(VmValueIdentity.storedValue(7.202400800266756)).isEqualTo(7.202400800266);
        assertThat(VmValueIdentity.storedValue(7.20240080026)).isEqualTo(7.202400800259);
        assertThat(VmValueIdentity.storedValue(1.2345678901234567e-13)).isEqualTo(1.2345678901233998e-13);
        assertThat(VmValueIdentity.storedValue(123456789.01234567)).isEqualTo(123456789.01234569);
        assertThat(VmValueIdentity.storedValue(Math.nextUp(1.0))).isEqualTo(1);
        assertThat(VmValueIdentity.storedValue(Math.nextDown(100.0))).isEqualTo(100);
    }

    /** 整数、符号和非有限边界不可被小数编码路径改变语义。 */
    @Test void preservesIntegerCountersAndRejectsNonFiniteValues() {
        assertThat(VmValueIdentity.storedValue(9007199254740991d)).isEqualTo(9007199254740991d);
        assertThat(VmValueIdentity.storedValue(-7.202400800266756)).isEqualTo(-7.202400800266);
        assertThat(Double.doubleToLongBits(VmValueIdentity.storedValue(-0.0))).isZero();
        assertThatThrownBy(()->VmValueIdentity.storedValue(Double.NaN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->VmValueIdentity.storedValue(Double.POSITIVE_INFINITY)).isInstanceOf(IllegalArgumentException.class);
    }

    /** 同一存储表示不能抹去两个原始 IEEE 数值之间的内容冲突。 */
    @Test void originalHashRetainsDifferencesEvenWhenVmEncodingCollapsesThem() {
        var series=MetricPointIdentity.series(nextId(),nextId(),new MetricTypes.Series("lisops_host_cpu_utilization_percent_v1",Map.of()));
        var point=MetricPointIdentity.point(series,1760000000000L);
        double original=7.202400800266756,changed=Math.nextUp(original);
        assertThat(MetricPointIdentity.contentHash(point,original)).isNotEqualTo(MetricPointIdentity.contentHash(point,changed));
        assertThat(MetricPointIdentity.storageHash(point,original)).isEqualTo(MetricPointIdentity.storageHash(point,changed));
        assertThat(MetricPointIdentity.storageHash(point,original)).isEqualTo(MetricPointIdentity.contentHash(point,7.202400800266));
    }
}
