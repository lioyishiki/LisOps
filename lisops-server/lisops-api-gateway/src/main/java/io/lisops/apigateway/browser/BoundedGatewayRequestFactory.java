package io.lisops.apigateway.browser;

import io.lisops.contracts.EntityId;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.AbstractClientHttpRequest;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpResponse;

/** 仅桥接 Spring 请求工厂与现有 OkHttp 总期限、有界预读；不实现路由及代理复制。 */
public final class BoundedGatewayRequestFactory implements ClientHttpRequestFactory, AutoCloseable {
    private final OkHttpClient transport = new OkHttpClient.Builder().connectTimeout(Duration.ofSeconds(1))
            .readTimeout(Duration.ofSeconds(10)).writeTimeout(Duration.ofSeconds(10))
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build();

    /**
     * 创建由官方代理写入头和有界正文的 Spring 请求。
     *
     * @param uri 项目边界已经验证的控制面地址
     * @param method 原始 HTTP 方法
     * @return 与同一底层连接池关联的 Spring 请求
     */
    @Override public ClientHttpRequest createRequest(URI uri, HttpMethod method) {
        return new GatewayClientRequest(uri, method);
    }

    /**
     * 固定合成、普通和诊断总期限，包含响应头成功后的全部正文读取。
     *
     * @param uri 已验证的目标地址
     * @return 适用于当前业务路径的总调用期限
     */
    static Duration deadline(URI uri) {
        String path = uri.getPath();
        if (path.equals("/foundation/ai/diagnose")) return Duration.ofSeconds(3);
        return Duration.ofSeconds(path.contains("/evidence") || path.endsWith("/diagnostic-query") ? 13 : 5);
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

    /** 标准 Spring 请求只保存官方代理已复制的头与正文。 */
    private final class GatewayClientRequest extends AbstractClientHttpRequest {
        private final URI uri;
        private final HttpMethod method;
        private final ByteArrayOutputStream content = new ByteArrayOutputStream();

        /**
         * 目标和方法由受控路由提供，桥接不发现服务或选择其它目标。
         *
         * @param uri 受控路由已验证的上游地址
         * @param method 原始 HTTP 方法
         */
        private GatewayClientRequest(URI uri, HttpMethod method) { this.uri = uri; this.method = method; }
        /** @return 受控目标地址 */
        @Override public URI getURI() { return uri; }
        /** @return 原始 HTTP 方法 */
        @Override public HttpMethod getMethod() { return method; }
        /**
         * @param headers 官方代理提供的头，由执行阶段复制到真实请求
         * @return 接收官方代理复制的有界原始字节的内存流
         */
        @Override protected OutputStream getBodyInternal(HttpHeaders headers) { return content; }

        /**
         * 在官方代理取得响应前完成限长预读，失败不会向浏览器提交部分成功响应。
         *
         * @param headers 官方代理提供的允许头集合
         * @return 已完整验证预算的 Spring 响应
         * @throws IOException 传输、总期限、缺少正文或响应超限
         */
        @Override protected ClientHttpResponse executeInternal(HttpHeaders headers) throws IOException {
            RequestBody body = Set.of(HttpMethod.GET, HttpMethod.HEAD).contains(method) ? null
                    : RequestBody.create(content.toByteArray(), MediaType.get("application/json"));
            Request.Builder request = new Request.Builder().url(uri.toString()).method(method.name(), body);
            headers.forEach((name, values) -> values.forEach(headerValue -> request.addHeader(name, headerValue)));
            var call = transport.newCall(request.build());
            call.timeout().timeout(deadline(uri).toMillis(), TimeUnit.MILLISECONDS);
            try (var upstream = call.execute()) {
                int maximum = maximumResponse(uri);
                if (upstream.body() == null) throw new IOException("HTTP_RESPONSE_BODY_MISSING");
                byte[] payload = upstream.body().byteStream().readNBytes(maximum + 1);
                if (payload.length > maximum) throw new IOException("HTTP_RESPONSE_TOO_LARGE");
                HttpHeaders responseHeaders = new HttpHeaders();
                upstream.headers().toMultimap().forEach(responseHeaders::put);
                return new BufferedResponse(upstream.code(), upstream.message(), responseHeaders, payload);
            }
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
    private record BufferedResponse(int status, String statusText, HttpHeaders headers, byte[] content) implements ClientHttpResponse {
        /** @return 上游原始状态码，包括受控错误与重定向状态 */
        @Override public HttpStatusCode getStatusCode() { return HttpStatusCode.valueOf(status); }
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
