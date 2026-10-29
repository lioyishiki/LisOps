package io.lisops.apigateway.browser;

import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.http.RequestContext;
import io.lisops.foundation.security.BrowserSecurityProperties;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Set;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.cloud.gateway.server.mvc.handler.ProxyExchange;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

/** 仅保留发现、原始 URL、可信身份和允许头策略；HTTP 代理行为由 Gateway MVC 实现。 */
@Component
public class GatewayForwardingHandler {
    private static final Set<String> REQUEST_HEADERS = Set.of("Cookie", "Content-Type", "Origin", "X-CSRF-Token");
    private static final Set<String> RESPONSE_HEADERS = Set.of("Set-Cookie", "Content-Type", "Cache-Control",
            "Content-Disposition", "X-Content-Type-Options");
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]");
    private final LoadBalancerClient balancing;
    private final String controlService;
    private final BrowserSecurityProperties security;
    private final ProxyExchange exchange;

    /**
     * 注入官方负载均衡及代理，不创建第二个发现或转发框架。
     *
     * @param balancing 官方 Nacos 发现支持的 Spring Cloud 负载均衡
     * @param runtime 当前环境，用于选择隔离后的控制面服务名
     * @param security 浏览器传输及可信服务身份配置
     * @param exchange 官方 Gateway MVC 代理
     */
    public GatewayForwardingHandler(LoadBalancerClient balancing, RuntimeProperties runtime,
                                    BrowserSecurityProperties security, ProxyExchange exchange) {
        this.balancing = balancing;
        this.controlService = "lisops-" + runtime.environment() + "-control-plane";
        this.security = security;
        this.exchange = exchange;
    }

    /**
     * 限长后才发现上游，传播允许头并覆盖浏览器不能提供的服务及客户端身份。
     *
     * @param incoming 已经过 Servlet 浏览器安全链的业务请求
     * @return 官方代理生成的有界响应
     * @throws IOException 读取浏览器请求正文失败
     */
    public ServerResponse business(ServerRequest incoming) throws IOException {
        ServerRequest bounded = BufferedGatewayRequest.read(incoming);
        HttpHeaders headers = traceHeaders();
        for (String name : REQUEST_HEADERS) {
            String headerValue = incoming.servletRequest().getHeader(name);
            if (headerValue != null) headers.set(name, headerValue);
        }
        headers.set("X-Lisops-Service-Token", security.serviceToken());
        headers.set("X-Lisops-Client-Address", incoming.servletRequest().getRemoteAddr());
        return forward(bounded, headers, (upstream, response) -> RESPONSE_HEADERS.forEach(name -> {
            if (upstream.getHeaders().containsKey(name)) response.headers().put(name, upstream.getHeaders().get(name));
        }));
    }

    /**
     * 合成诊断不传播浏览器 Cookie，仅携带当前追踪和 JSON 媒体类型。
     *
     * @param incoming foundation-test 下的合成诊断请求
     * @return 保留上游状态和固定 JSON 类型的官方转发响应
     * @throws IOException 读取合成请求正文失败
     */
    public ServerResponse diagnose(ServerRequest incoming) throws IOException {
        ServerRequest bounded = BufferedGatewayRequest.read(incoming);
        HttpHeaders headers = traceHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return forward(bounded, headers, (upstream, response) -> response.headers().setContentType(MediaType.APPLICATION_JSON));
    }

    /**
     * 使用官方代理的请求合同，保留原始查询串，避免解码后重新编码改变查询语义。
     *
     * @param request 已经限长并可供官方代理读取的请求
     * @param headers 经过允许列表和可信身份注入的头
     * @param responseHeaders 当前路由允许传播的响应头策略
     * @return 官方代理的响应
     * @throws ApiException 发现或传输不可用，或查询串违反预算
     */
    private ServerResponse forward(ServerRequest request, HttpHeaders headers, ProxyExchange.ResponseConsumer responseHeaders) {
        URI endpoint = endpoint(request);
        try {
            return exchange.exchange(exchange.request(request).uri(endpoint).headers(headers)
                    .responseConsumer(responseHeaders).build());
        } catch (UncheckedIOException unavailable) { throw unavailable(); }
    }

    /**
     * 官方负载均衡选择环境内实例；生产使用 TLS，显式 HTTP 仅允许回环目标。
     *
     * @param request 保留原始 Servlet URL 的已验证请求
     * @return 发现目标的原始路径和查询串地址
     * @throws ApiException 查询超限、服务不可用或发现地址不符合传输边界
     */
    private URI endpoint(ServerRequest request) {
        String query = request.servletRequest().getQueryString();
        if (query != null && query.length() > 4096) throw oversizedRequest();
        ServiceInstance instance = controlInstance();
        if (security.localLoopbackHttp() && !LOOPBACK_HOSTS.contains(instance.getHost())) throw unavailable();
        try {
            URI origin = new URI(security.localLoopbackHttp() ? "http" : "https", null, instance.getHost(), instance.getPort(), null, null, null);
            return URI.create(origin + request.servletRequest().getRequestURI() + (query == null ? "" : "?" + query));
        } catch (URISyntaxException | IllegalArgumentException invalid) {
            throw new ApiException("INVALID_ARGUMENT", "请求参数格式错误", HttpStatus.BAD_REQUEST);
        }
    }

    /**
     * 仅包围外部负载均衡调用的框架异常，统一隐藏发现故障细节。
     *
     * @return 官方负载均衡选择的可用实例
     * @throws ApiException 没有可用实例或外部发现调用失败
     */
    private ServiceInstance controlInstance() {
        ServiceInstance selected;
        try { selected = balancing.choose(controlService); }
        catch (RuntimeException unavailable) { throw unavailable(); }
        if (selected == null) throw unavailable();
        return selected;
    }

    /**
     * 当前 Servlet 追踪链已建立上下文，浏览器原始追踪头不能覆盖服务端跨度。
     *
     * @return 当前服务端跨度及请求标识的传播头
     */
    private static HttpHeaders traceHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("traceparent", RequestContext.current().traceparent());
        headers.set("X-Request-Id", RequestContext.current().requestId());
        return headers;
    }

    /** @return 不泄露上游地址、正文或大小的固定路由不可用错误 */
    static ApiException unavailable() {
        return new ApiException("ROUTE_UNAVAILABLE", "服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE);
    }

    /** @return 保持请求正文与查询串超限原有公开语义的参数错误 */
    static ApiException oversizedRequest() {
        return new ApiException("INVALID_ARGUMENT", "请求超过大小限制", HttpStatus.BAD_REQUEST);
    }
}
