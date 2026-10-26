package io.lisops.foundation.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.BoundedHttpTransport;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.stereotype.Component;

/** 封装时序数据库的基础写入、查询和健康检查，全部响应受传输期限及大小限制。 */
@Component
public class TimeSeriesClient {
    private final URI endpoint;
    private final BoundedHttpTransport transport;
    private final ObjectMapper json;

    /** 绑定外部时序原点和 JSON 编码器，按依赖预算创建有界传输。 */
    public TimeSeriesClient(DependencyProperties dependencies, ObjectMapper json) {
        endpoint = dependencies.metrics().endpoint();
        Duration timeout = dependencies.metrics().timeout();
        transport = new BoundedHttpTransport(timeout, timeout, 65536);
        this.json = json;
    }

    /** 写入经过环境标签和数值校验的合成样本，仅用于基础链路验证。 */
    public void writeSynthetic(String environment, double measurement) throws IOException, InterruptedException {
        if (!environment.matches("[a-z0-9-]{1,40}") || !Double.isFinite(measurement))
            throw new IllegalArgumentException("synthetic metric invalid");
        String sample = "lisops_foundation_fixture{environment=\"" + environment + "\"} " + measurement
                + " " + (System.currentTimeMillis() - 60000) + "\n";
        exchange(new Request.Builder().url(endpoint.resolve("/api/v1/import/prometheus").toString())
                .post(RequestBody.create(sample, MediaType.get("text/plain; charset=utf-8"))).build());
    }

    /** 限制查询表达式长度并按 URL 编码提交，返回解析后的时序查询结果。 */
    public JsonNode query(String expression) throws IOException, InterruptedException {
        if (expression == null || expression.length() > 512) throw new IllegalArgumentException("query invalid");
        String query = URLEncoder.encode(expression, StandardCharsets.UTF_8);
        String response = exchange(new Request.Builder().url(endpoint.resolve("/api/v1/query?nocache=1&query=" + query).toString())
                .get().build());
        return json.readTree(response);
    }

    /** 请求时序数据库健康入口，非成功状态或传输失败向上抛出。 */
    public boolean available() throws IOException, InterruptedException {
        exchange(new Request.Builder().url(endpoint.resolve("/health").toString()).get().build());
        return true;
    }

    /** 关闭时序请求使用的有界 HTTP 传输资源。 */
    @PreDestroy public void close() { transport.close(); }

    /** 统一执行时序 HTTP 请求，非成功状态转换为固定传输错误。 */
    private String exchange(Request request) throws IOException {
        var response = transport.exchange(request);
        if (response.statusCode() < 200 || response.statusCode() > 299)
            throw new IOException("METRICS_REQUEST_REJECTED");
        return new String(response.body(), StandardCharsets.UTF_8);
    }
}
