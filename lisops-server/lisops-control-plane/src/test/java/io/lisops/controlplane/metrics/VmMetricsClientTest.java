package io.lisops.controlplane.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.metrics.MetricTypes;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** 验证 VM 原始响应的标签、毫秒和物理重复边界，不发起网络请求。 */
class VmMetricsClientTest {
    /** 精确原点保留物理重复，错误标签、浮点时间和错配数组明确失败。 */
    @Test void rawExportRequiresExactLabelsAndIntegralMilliseconds() throws Exception {
        var configuration=new DependencyProperties(null,null,null,null,new DependencyProperties.Metrics(URI.create("http://metrics.invalid"),Duration.ofSeconds(2)),null);
        var client=new VmMetricsClient(configuration,new ObjectMapper());
        try {
            var series=MetricPointIdentity.series(UUID.randomUUID(),UUID.randomUUID(),new MetricTypes.Series("lisops_host_cpu_load1_v1",Map.of()));
            var read=new VmMetricsClient.Read(List.of(series),1000,1002);
            String encoded="{\"metric\":"+series.labels()+",\"values\":[1,1],\"timestamps\":[1000,1000]}";
            assertThat(client.parse(bytes(encoded),read)).hasSize(2);
            assertThatThrownBy(()->client.parse(bytes(encoded.replace("host_id","unauthorized_label")),read)).isInstanceOf(IOException.class);
            assertThatThrownBy(()->client.parse(bytes(encoded.replace("[1000,1000]","[1000.0,1000]")),read)).isInstanceOf(IOException.class);
            assertThatThrownBy(()->client.parse(bytes(encoded.replace("[1,1]","[1]")),read)).isInstanceOf(IOException.class);
        } finally { client.close(); }
    }

    /**
     * 编码 VM NDJSON fixture。
     * @param encoded 原始响应
     * @return UTF-8 字节
     */
    private static byte[] bytes(String encoded) { return encoded.getBytes(StandardCharsets.UTF_8); }
}
