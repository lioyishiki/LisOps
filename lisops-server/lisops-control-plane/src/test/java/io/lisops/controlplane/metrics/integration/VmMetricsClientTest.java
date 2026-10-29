package io.lisops.controlplane.metrics.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.lisops.controlplane.metrics.dto.MetricPointTypes;
import io.lisops.controlplane.metrics.validation.MetricPointIdentity;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.metrics.MetricTypes;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证 VM 原始响应的标签、毫秒和物理重复边界，不发起网络请求。 */
class VmMetricsClientTest {
    /**
     * 精确原点保留物理重复，错误标签、浮点时间和错配数组明确失败。
     *
     * @throws Exception 解析合成 VM 原点导出正文失败
     */
    @Test void rawExportRequiresExactLabelsAndIntegralMilliseconds() throws Exception {
        var configuration=new DependencyProperties(null,null,null,null,new DependencyProperties.Metrics(URI.create("http://metrics.invalid"),Duration.ofSeconds(2)),null);
        var client=new VmMetricsClient(configuration,new ObjectMapper().registerModule(new io.lisops.foundation.http.EntityIdJsonModule()));
        try {
            var series=MetricPointIdentity.series(nextId(),nextId(),new MetricTypes.Series("lisops_host_cpu_load1_v1",Map.of()));
            var read=new VmMetricsClient.Read(List.of(series),1000,1002);
            String encoded="{\"metric\":"+series.labels()+",\"values\":[1,1],\"timestamps\":[1000,1000]}";
            assertThat(client.parse(bytes(encoded),read)).hasSize(2);
            assertThatThrownBy(()->client.parse(bytes(encoded.replace("host_id","unauthorized_label")),read)).isInstanceOf(IOException.class);
            assertThatThrownBy(()->client.parse(bytes(encoded.replace("[1000,1000]","[1000.0,1000]")),read)).isInstanceOf(IOException.class);
            assertThatThrownBy(()->client.parse(bytes(encoded.replace("[1,1]","[1]")),read)).isInstanceOf(IOException.class);
        } finally { client.close(); }
    }

    /**
     * 二百条内部系列共享一次表单导出，公开查询仍保持二十条限制。
     *
     * @throws Exception 启动回环 HTTP 服务或执行有界批量原点读取失败
     */
    @Test void internalVerificationExportsAllSelectorsInOneBoundedHttpCall() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var calls=new AtomicInteger();
        var submitted=new AtomicReference<String>();
        server.createContext("/api/v1/export",exchange->{
            calls.incrementAndGet();
            submitted.set(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
            assertThat(exchange.getRequestMethod()).isEqualTo("POST");
            exchange.sendResponseHeaders(200,-1); exchange.close();
        });
        server.start();
        var configuration=new DependencyProperties(null,null,null,null,new DependencyProperties.Metrics(URI.create("http://127.0.0.1:"+server.getAddress().getPort()),Duration.ofSeconds(2)),null);
        var client=new VmMetricsClient(configuration,new ObjectMapper().registerModule(new io.lisops.foundation.http.EntityIdJsonModule()));
        try {
            List<MetricPointTypes.SeriesKey> series=new ArrayList<>();
            for (int index=0;index<200;index++) series.add(MetricPointIdentity.series(nextId(),nextId(),new MetricTypes.Series("lisops_host_cpu_load1_v1",Map.of())));
            var read=new VmMetricsClient.Read(series,1000,1002);
            assertThat(client.readForVerification(read)).isEmpty();
            assertThat(calls.get()).isEqualTo(1);
            assertThat(submitted.get().split("match%5B%5D=",-1)).hasSize(201);
            assertThat(submitted.get()).contains("reduce_mem_usage=1","start=1.000","end=1.001");
            assertThatThrownBy(()->client.read(read)).isInstanceOf(IllegalArgumentException.class);
            assertThat(calls.get()).isEqualTo(1);
        } finally { client.close(); server.stop(0); }
    }

    /**
     * 编码 VM NDJSON fixture。
     * @param encoded 原始响应
     * @return UTF-8 字节
     */
    private static byte[] bytes(String encoded) { return encoded.getBytes(StandardCharsets.UTF_8); }
}
