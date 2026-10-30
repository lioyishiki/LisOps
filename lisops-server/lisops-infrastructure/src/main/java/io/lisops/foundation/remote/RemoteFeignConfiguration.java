package io.lisops.foundation.remote;

import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Client;
import feign.Request;
import feign.RequestInterceptor;
import feign.Retryer;
import feign.codec.Decoder;
import feign.codec.ErrorDecoder;
import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.http.RequestContext;
import io.lisops.foundation.security.SecuritySecrets;
import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory;
import org.springframework.cloud.openfeign.loadbalancer.FeignBlockingLoadBalancerClient;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;

/** Feign 子上下文配置；不进入全局扫描，避免不同业务期限互相覆盖。 */
public abstract class RemoteFeignConfiguration {
    private final int timeoutSeconds;
    private final int maximumBodyBytes;

    /**
     * 绑定当前声明式客户端的总期限和响应字节上限。
     *
     * @param timeoutSeconds 完整远程调用的总期限秒数，同时作为读写期限
     * @param maximumBodyBytes 解码前最多允许读取的响应字节数
     */
    protected RemoteFeignConfiguration(int timeoutSeconds, int maximumBodyBytes) {
        this.timeoutSeconds = timeoutSeconds;
        this.maximumBodyBytes = maximumBodyBytes;
    }

    /** 普通身份接口的传输预算。 */
    public static class Control extends RemoteFeignConfiguration {
        /**
         * 为身份及连接控制调用限定三秒总期限和 64 KiB 响应上限。
         */
        public Control() { super(3, 65536); }
    }
    /** 指标批次的传输预算。 */
    public static class Metrics extends RemoteFeignConfiguration {
        /**
         * 为指标批次限定十二秒总期限和 256 KiB 响应上限。
         */
        public Metrics() { super(12, 262144); }
    }
    /** 随机挑战与归属探测的传输预算。 */
    public static class Probe extends RemoteFeignConfiguration {
        /**
         * 为随机挑战及精确归属探测限定八秒总期限和 64 KiB 响应上限。
         */
        public Probe() { super(8, 65536); }
    }
    /** 控制面证据首跳的传输预算。 */
    public static class Evidence extends RemoteFeignConfiguration {
        /**
         * 为控制面证据首跳限定十秒总期限和 256 KiB 响应上限。
         */
        public Evidence() { super(10, 262144); }
    }
    /** 网关之间精确证据转发的传输预算。 */
    public static class OwnerEvidence extends RemoteFeignConfiguration {
        /**
         * 为网关间精确证据转发限定十一秒总期限和 264 KiB 响应上限。
         */
        public OwnerEvidence() { super(11, 270336); }
    }

    /**
     * 交由 Spring 关闭连接池；OkHttp 总期限覆盖解码前读取慢响应体。
     *
     * @return 当前 Feign 子上下文独有、由容器负责关闭的传输资源
     */
    @Bean public TransportResources remoteTransportResources() { return new TransportResources(timeoutSeconds); }

    /**
     * 采用官方 Feign OkHttp 与官方阻塞负载均衡，禁止另建服务选择算法。
     *
     * @param resources 当前客户端子上下文持有的 OkHttp 资源
     * @param balancing 官方阻塞式服务实例选择器
     * @param factory 官方负载均衡客户端工厂
     * @param properties 内部传输安全配置，用于核对发现实例的协议
     * @return 使用官方负载均衡并核对内部传输协议的 Feign 客户端
     */
    @Bean public Client remoteClient(TransportResources resources, LoadBalancerClient balancing,
                                    LoadBalancerClientFactory factory, AgentServiceProperties properties) {
        return new FeignBlockingLoadBalancerClient(new feign.okhttp.OkHttpClient(resources.client), balancing, factory,
                java.util.List.of((request, instance) -> {
                    var endpoint = java.net.URI.create(request.url());
                    var expected = properties.internalEndpoint(instance.getHost(), instance.getPort(), "");
                    if (!expected.getScheme().equals(endpoint.getScheme()))
                        throw new IllegalArgumentException("INTERNAL_TRANSPORT_REQUIRES_TLS");
                    return request;
                }));
    }

    /**
     * 设置连接与读期限；完整调用另由 OkHttp callTimeout 约束。
     *
     * @return 一秒连接期限、当前业务读取期限且禁止重定向的请求选项
     */
    @Bean public Request.Options remoteOptions() { return new Request.Options(1, TimeUnit.SECONDS, timeoutSeconds, TimeUnit.SECONDS, false); }

    /**
     * 身份消费与提交均不能因框架默认行为重试。
     *
     * @return 对所有调用禁用 Feign 自动重试的固定策略
     */
    @Bean public Retryer remoteRetryer() { return Retryer.NEVER_RETRY; }

    /**
     * 传播专用服务身份、合法请求标识及标准 traceparent，不记录秘密正文。
     *
     * @param properties 提供并校验专用内部服务身份的配置
     * @return 为调用注入服务身份、请求标识及已有追踪上下文的拦截器
     */
    @Bean public RequestInterceptor remoteIdentity(AgentServiceProperties properties) {
        return template -> {
            properties.validate();
            template.header("X-Lisops-Agent-Service-Token", properties.serviceToken());
            RequestContext context = RequestContext.current();
            String requestId = template.headers().getOrDefault("X-Request-Id", java.util.List.of()).stream()
                    .findFirst().orElse(context == null ? UUID.randomUUID().toString() : context.requestId());
            template.removeHeader("X-Request-Id");
            template.header("X-Request-Id", safeRequestId(requestId));
            if (context != null) template.header("traceparent", context.traceparent());
        };
    }

    /**
     * 在 Jackson 解析前检查真实读取长度，覆盖未知长度和分块响应。
     *
     * @param json 解码受限响应正文的项目 JSON 编码器
     * @return 拒绝缺失、超预算或非对象正文，并在读取后关闭响应流的解码器
     */
    @Bean public Decoder remoteDecoder(ObjectMapper json) {
        return (response, type) -> {
            if (response.body() == null || response.body().length() != null && response.body().length() > maximumBodyBytes)
                throw new IOException("HTTP_RESPONSE_TOO_LARGE_OR_MISSING");
            try (var stream = response.body().asInputStream()) {
                byte[] content = stream.readNBytes(maximumBodyBytes + 1);
                if (content.length > maximumBodyBytes) throw new IOException("HTTP_RESPONSE_TOO_LARGE");
                var document = json.readTree(content);
                if (document == null || !document.isObject()) throw new IOException("HTTP_RESPONSE_OBJECT_REQUIRED");
                return document;
            }
        };
    }

    /**
     * 只按状态映射稳定错误，禁止把上游正文或凭据放进异常。
     *
     * @return 将上游 HTTP 状态转换为公开安全异常的错误解码器
     */
    @Bean public ErrorDecoder remoteErrors() { return (method, response) -> rejected(response.status()); }

    /**
     * 生成可在 HTTP 头传播的原请求标识或稳定摘要。
     *
     * @param requestId 原始调用标识，由调用上下文提供或为本次调用生成
     * @return 符合受限字符和长度时返回原标识，否则返回 SHA-256 摘要
     */
    public static String safeRequestId(String requestId) {
        return requestId.matches("[a-zA-Z0-9._-]{1,64}") ? requestId : SecuritySecrets.sha256(requestId);
    }

    /**
     * 将身份及协议拒绝映射为既有公开状态。
     *
     * @param status 上游返回的 HTTP 错误状态码
     * @return 保留公开状态语义且不包含上游正文的安全异常，尚未抛出
     */
    private static ApiException rejected(int status) {
        HttpStatus failure = switch (status) {
            case 400 -> HttpStatus.BAD_REQUEST;
            case 401, 403 -> HttpStatus.UNAUTHORIZED;
            case 409 -> HttpStatus.CONFLICT;
            case 410 -> HttpStatus.GONE;
            default -> HttpStatus.SERVICE_UNAVAILABLE;
        };
        return new ApiException("AGENT_REQUEST_REJECTED", "探针身份或请求已失效", failure);
    }

    /** 管理 Feign 使用的 OkHttp 资源，禁止重定向和连接故障重试。 */
    public static final class TransportResources implements AutoCloseable {
        private final okhttp3.OkHttpClient client;
        /**
         * 建立当前客户端专用的连接池和总期限，禁止重定向与连接失败重试以避免重复副作用。
         *
         * @param timeoutSeconds 完整调用与读写操作的期限秒数；连接期限固定为一秒
         */
        public TransportResources(int timeoutSeconds) {
            client = new okhttp3.OkHttpClient.Builder().callTimeout(Duration.ofSeconds(timeoutSeconds))
                    .connectTimeout(Duration.ofSeconds(1)).readTimeout(Duration.ofSeconds(timeoutSeconds))
                    .writeTimeout(Duration.ofSeconds(timeoutSeconds)).retryOnConnectionFailure(false)
                    .followRedirects(false).followSslRedirects(false).build();
        }
        /** 容器停止时取消未完成调用并清理连接池。 */
        @Override public void close() {
            client.dispatcher().cancelAll();
            client.dispatcher().executorService().shutdownNow();
            client.connectionPool().evictAll();
        }
    }
}
