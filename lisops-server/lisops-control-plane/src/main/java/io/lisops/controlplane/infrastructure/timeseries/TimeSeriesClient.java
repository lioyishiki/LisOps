package io.lisops.controlplane.infrastructure.timeseries;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.BoundedHttpTransport;
import io.lisops.foundation.integration.DependencyProperties;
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

    /**
     * 绑定外部时序原点和 JSON 编码器，按依赖预算创建有界传输。
     *
     * @param dependencies 外部依赖地址、身份及有界超时配置
     * @param json 项目使用的 JSON 编码器；严格边界按需复制配置
     */
    public TimeSeriesClient(DependencyProperties dependencies, ObjectMapper json) {
        endpoint = dependencies.metrics().endpoint();
        Duration timeout = dependencies.metrics().timeout();
        transport = new BoundedHttpTransport(timeout, timeout, 65536);
        this.json = json;
    }

    /**
     * 写入经过环境标签和数值校验的合成样本，仅用于基础链路验证。
     *
     * @param environment 合成样本的受限环境标签，用于限定查询到本例时序
     * @param measurement 合成时序样本值，必须是有限浮点数
     * @throws IOException 网络、请求正文或受控资源读取失败
     * @throws InterruptedException 为接口保留的声明异常；当前 HTTP 实现没有直接抛出路径
     * @throws IllegalArgumentException 环境标签非法或样本值不是有限浮点数
     */
    public void writeSynthetic(String environment, double measurement) throws IOException, InterruptedException {
        if (!environment.matches("[a-z0-9-]{1,40}") || !Double.isFinite(measurement))
            throw new IllegalArgumentException("synthetic metric invalid");
        String sample = "lisops_foundation_fixture{environment=\"" + environment + "\"} " + measurement
                + " " + (System.currentTimeMillis() - 60000) + "\n";
        exchange(new Request.Builder().url(endpoint.resolve("/api/v1/import/prometheus").toString())
                .post(RequestBody.create(sample, MediaType.get("text/plain; charset=utf-8"))).build());
    }

    /**
     * 限制查询表达式长度并按 URL 编码提交，返回解析后的时序查询结果。
     *
     * @param expression 最长 512 字符的时序查询表达式
     * @return 时序接口响应正文的 JSON 解析结果；空正文按编码器语义可返回 null
     * @throws IOException 网络、请求正文或受控资源读取失败
     * @throws InterruptedException 为接口保留的声明异常；当前 HTTP 实现没有直接抛出路径
     * @throws IllegalArgumentException 查询表达式缺失或超过 512 字符
     */
    public JsonNode query(String expression) throws IOException, InterruptedException {
        if (expression == null || expression.length() > 512) throw new IllegalArgumentException("query invalid");
        String query = URLEncoder.encode(expression, StandardCharsets.UTF_8);
        String response = exchange(new Request.Builder().url(endpoint.resolve("/api/v1/query?nocache=1&query=" + query).toString())
                .get().build());
        return json.readTree(response);
    }

    /**
     * 请求时序数据库健康入口，非成功状态或传输失败向上抛出。
     *
     * @return 健康入口返回成功状态时为 true，失败以异常体现
     * @throws IOException 网络、请求正文或受控资源读取失败
     * @throws InterruptedException 为接口保留的声明异常；当前 HTTP 实现没有直接抛出路径
     */
    public boolean available() throws IOException, InterruptedException {
        exchange(new Request.Builder().url(endpoint.resolve("/health").toString()).get().build());
        return true;
    }

    /** 关闭时序请求使用的有界 HTTP 传输资源。 */
    @PreDestroy public void close() { transport.close(); }

    /**
     * 统一执行时序 HTTP 请求，非成功状态转换为固定传输错误。
     *
     * @param request 已经构造完成的目标 HTTP 请求
     * @return 成功 HTTP 响应正文按 UTF-8 解码的文本，空正文返回空字符串
     * @throws IOException 请求传输失败、响应超限或时序接口返回非成功状态
     */
    private String exchange(Request request) throws IOException {
        var response = transport.exchange(request);
        if (response.statusCode() < 200 || response.statusCode() > 299)
            throw new IOException("METRICS_REQUEST_REJECTED");
        return new String(response.body(), StandardCharsets.UTF_8);
    }
}
