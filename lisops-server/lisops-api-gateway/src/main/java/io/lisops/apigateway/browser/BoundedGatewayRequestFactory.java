package io.lisops.apigateway.browser;

import io.lisops.contracts.EntityId;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import okhttp3.OkHttpClient;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.InterceptingClientHttpRequestFactory;
import org.springframework.http.client.OkHttp3ClientHttpRequestFactory;

/**
 * 委托 Spring 官方工厂执行 HTTP 传输，仅保留项目正文合同、路径预算与提交前完整预读。
 * Spring 6 的 OkHttp 工厂将在 Spring 7 移除，升级时须重新评估同时满足总期限与禁重试的官方传输。
 */
public final class BoundedGatewayRequestFactory implements ClientHttpRequestFactory, AutoCloseable {
    private static final Duration FOUNDATION_DEADLINE = Duration.ofSeconds(3);
    private static final Duration ORDINARY_DEADLINE = Duration.ofSeconds(5);
    private static final Duration DIAGNOSTIC_DEADLINE = Duration.ofSeconds(13);
    private final OkHttpClient transport = new OkHttpClient.Builder().connectTimeout(Duration.ofSeconds(1))
            .readTimeout(Duration.ofSeconds(10)).writeTimeout(Duration.ofSeconds(10))
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build();
    private final Map<Duration, ClientHttpRequestFactory> factories = Map.of(
            FOUNDATION_DEADLINE, boundedFactory(FOUNDATION_DEADLINE),
            ORDINARY_DEADLINE, boundedFactory(ORDINARY_DEADLINE),
            DIAGNOSTIC_DEADLINE, boundedFactory(DIAGNOSTIC_DEADLINE));

    /**
     * 创建由官方代理写入头和有界正文的 Spring 请求。
     *
     * @param uri 项目边界已经验证的控制面地址
     * @param method 原始 HTTP 方法
     * @return 与同一底层连接池关联的 Spring 请求
     * @throws IOException 官方工厂创建请求失败
     */
    @Override public ClientHttpRequest createRequest(URI uri, HttpMethod method) throws IOException {
        return factories.get(deadline(uri)).createRequest(uri, method);
    }

    /**
     * 固定合成、普通和诊断总期限，包含响应头成功后的全部正文读取。
     *
     * @param uri 已验证的目标地址
     * @return 适用于当前业务路径的总调用期限
     */
    static Duration deadline(URI uri) {
        String path = uri.getPath();
        if (path.equals("/foundation/ai/diagnose")) return FOUNDATION_DEADLINE;
        return path.contains("/evidence") || path.endsWith("/diagnostic-query") ? DIAGNOSTIC_DEADLINE : ORDINARY_DEADLINE;
    }

    /**
     * 仅指标批量图表允许 16 MiB，合成夹具为 256 KiB，其余接口为 1 MiB。
     *
     * @param uri 已验证的目标地址
     * @return 可以对外写出前完整预读的最大字节数
     */
    static int maximumResponse(URI uri) {
        String path = uri.getPath();
        if (path.equals("/foundation/ai/diagnose")) return 262144;
        String prefix = "/api/v1/hosts/";
        String suffix = "/metrics/query";
        if (!path.startsWith(prefix) || !path.endsWith(suffix)
                || path.length() <= prefix.length() + suffix.length()) return 1048576;
        try {
            // 复用实体身份合同，只有规范雪花 ID 的精确指标路径获得批量响应预算。
            EntityId.parse(path.substring(prefix.length(), path.length() - suffix.length()));
            return 16777216;
        } catch (IllegalArgumentException invalidIdentity) {
            return 1048576;
        }
    }

    /** 关闭时取消未完成调用并释放共享连接池，官方代理不拥有这些底层资源。 */
    @Override public void close() {
        transport.dispatcher().cancelAll();
        transport.dispatcher().executorService().shutdownNow();
        transport.connectionPool().evictAll();
    }

    /**
     * 固定总期限的客户端共享连接池与调度器，Spring 官方拦截链拥有请求和响应转换。
     * 当前 Spring 6 工厂可保持 OkHttp 的禁重试合同，其移除风险由类级升级约束说明。
     *
     * @param timeout 包括响应头后正文读取的总调用期限
     * @return 追加项目有界预读策略的官方请求工厂
     */
    @SuppressWarnings("removal")
    private ClientHttpRequestFactory boundedFactory(Duration timeout) {
        var official = new OkHttp3ClientHttpRequestFactory(transport.newBuilder().callTimeout(timeout).build());
        return new InterceptingClientHttpRequestFactory(official, List.of(BoundedGatewayRequestFactory::bufferResponse));
    }

    /**
     * 在官方代理取得响应前完成限长预读，未知长度和多一字节均不能提交部分成功正文。
     *
     * @param request 官方代理提供的允许头、方法与受控目标
     * @param content 已通过请求预算的原始正文字节
     * @param execution Spring 官方请求复制及传输执行链
     * @return 网络流已关闭且预算验证完成的内存响应
     * @throws IOException 上游传输、总期限或响应字节预算失败
     */
    private static ClientHttpResponse bufferResponse(HttpRequest request, byte[] content,
                                                     ClientHttpRequestExecution execution) throws IOException {
        if (HttpMethod.GET.equals(request.getMethod()) || HttpMethod.HEAD.equals(request.getMethod())) {
            // 保持既有 GET/HEAD 忽略正文合同，移除拦截工厂自动推导的正文长度。
            request.getHeaders().remove(HttpHeaders.CONTENT_LENGTH);
            content = new byte[0];
        } else {
            // 既有写入传输固定为 JSON，不因委托官方工厂而改变空正文的媒体类型。
            request.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        }
        try (var upstream = execution.execute(request, content)) {
            int maximum = maximumResponse(request.getURI());
            byte[] payload = upstream.getBody().readNBytes(maximum + 1);
            if (payload.length > maximum) throw new IOException("HTTP_RESPONSE_TOO_LARGE");
            return new BufferedResponse(upstream.getStatusCode(), upstream.getStatusText(), upstream.getHeaders(), payload);
        }
    }

    /**
     * 已关闭网络响应后的有界结果，官方代理负责将其复制到浏览器。
     *
     * @param status 上游 HTTP 状态码
     * @param statusText 上游状态说明
     * @param headers 供路由允许列表筛选的原始响应头
     * @param content 已完成限长检查的完整正文
     */
    private record BufferedResponse(HttpStatusCode status, String statusText, HttpHeaders headers, byte[] content) implements ClientHttpResponse {
        /** @return 上游原始状态码，包括受控错误与重定向状态 */
        @Override public HttpStatusCode getStatusCode() { return status; }
        /** @return 上游状态说明，不写入公开错误消息 */
        @Override public String getStatusText() { return statusText; }
        /** @return 供路由允许列表筛选的原始响应头 */
        @Override public HttpHeaders getHeaders() { return headers; }
        /** @return 官方代理可读取的完整有界正文 */
        @Override public InputStream getBody() { return new ByteArrayInputStream(content); }
        /** 网络响应已在预读结束时关闭，此内存响应没有额外资源。 */
        @Override public void close() {}
    }
}
