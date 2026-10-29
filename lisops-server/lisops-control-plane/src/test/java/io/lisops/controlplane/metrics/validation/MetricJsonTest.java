package io.lisops.controlplane.metrics.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import jakarta.validation.Validation;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证 DTO 反序列化不接受任意标签、额外命令、重复键或隐式类型转换。 */
class MetricJsonTest {
    /** 一个合法固定系列可以解析，额外属性和重复键被拒绝。 */
    @Test void strictBoundaryRejectsUnknownDuplicateAndCoercedFields() {
        try (var validator=Validation.buildDefaultValidatorFactory()) {
            var boundary=new MetricJson(new ObjectMapper().findAndRegisterModules(),validator.getValidator());
            String valid="{\"metric\":\"lisops_host_cpu_load1_v1\",\"dimensions\":{}}";
            assertThat(boundary.read(bytes(valid),MetricTypes.Series.class).metric()).isEqualTo("lisops_host_cpu_load1_v1");
            assertThatThrownBy(()->boundary.read(bytes(valid.replace("{\"metric\"","{\"shell\":\"forbidden\",\"metric\"")),MetricTypes.Series.class)).isInstanceOf(ApiException.class);
            assertThatThrownBy(()->boundary.read(bytes("{\"metric\":\"one\",\"metric\":\"two\",\"dimensions\":{}}"),MetricTypes.Series.class)).isInstanceOf(ApiException.class);
            assertThatThrownBy(()->boundary.read(bytes(valid+" {}"),MetricTypes.Series.class)).isInstanceOf(ApiException.class);
            assertThatThrownBy(()->boundary.read(bytes("{\"metric\":123,\"dimensions\":{}}"),MetricTypes.Series.class)).isInstanceOf(ApiException.class);
        }
    }

    /**
     * 编码测试正文。
     * @param encoded JSON 文本
     * @return UTF-8 字节
     */
    private static byte[] bytes(String encoded) { return encoded.getBytes(StandardCharsets.UTF_8); }
}
