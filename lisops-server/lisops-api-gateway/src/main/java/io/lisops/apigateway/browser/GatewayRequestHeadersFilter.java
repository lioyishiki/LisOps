package io.lisops.apigateway.browser;

import io.lisops.apigateway.runtime.ReactiveRequestContext;
import io.lisops.foundation.security.BrowserSecurityProperties;
import java.net.InetSocketAddress;
import java.util.Set;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebExchange;

/** 在官方 Forwarded 等头处理之后执行最终允许列表，浏览器不能提供可信服务身份。 */
public final class GatewayRequestHeadersFilter implements HttpHeadersFilter, Ordered {
    private static final Set<String> ALLOWED = Set.of("Cookie", "Content-Type", "Origin", "X-CSRF-Token");
    private final BrowserSecurityProperties security;

    /**
     * @param security 由网关配置持有的控制面服务凭据
     */
    public GatewayRequestHeadersFilter(BrowserSecurityProperties security) {
        this.security = security;
    }

    /** @return 在所有官方请求头扩展之后重建允许头的顺序 */
    @Override public int getOrder() { return Ordered.LOWEST_PRECEDENCE; }

    /**
     * Host 与传输编码由官方 Netty 根据目标生成，长度仅来自实际验证过的正文。
     *
     * @param input 官方请求头过滤链提供的候选头
     * @param exchange 当前请求与真实追踪上下文
     * @return 允许的浏览器头、真实追踪及受控服务身份
     */
    @Override public HttpHeaders filter(HttpHeaders input, ServerWebExchange exchange) {
        HttpHeaders outgoing = traceHeaders(exchange);
        if (exchange.getRequest().getURI().getPath().equals("/foundation/ai/diagnose")) {
            outgoing.setContentType(MediaType.APPLICATION_JSON);
        } else {
            ALLOWED.forEach(name -> {
                String first = input.getFirst(name);
                if (first != null) outgoing.set(name, first);
            });
            outgoing.set("X-Lisops-Service-Token", security.serviceToken());
            outgoing.set("X-Lisops-Client-Address", clientAddress(exchange));
        }
        applyBodyHeaders(outgoing, exchange);
        return outgoing;
    }

    /**
     * @param exchange 当前响应式请求
     * @return 不依赖 ThreadLocal 的服务端追踪及请求身份头
     */
    private static HttpHeaders traceHeaders(ServerWebExchange exchange) {
        var context = ReactiveRequestContext.current(exchange);
        HttpHeaders headers = new HttpHeaders();
        headers.set("traceparent", context.traceparent());
        headers.set("X-Request-Id", context.requestId());
        return headers;
    }

    /**
     * @param outgoing 最终允许转发的头
     * @param exchange 含已验证正文字节数的请求
     */
    private static void applyBodyHeaders(HttpHeaders outgoing, ServerWebExchange exchange) {
        HttpMethod method = exchange.getRequest().getMethod();
        if (!HttpMethod.GET.equals(method) && !HttpMethod.HEAD.equals(method)) {
            outgoing.setContentType(MediaType.APPLICATION_JSON);
            int length = exchange.getRequiredAttribute(GatewayRequestPolicyFilter.BODY_LENGTH_ATTRIBUTE);
            outgoing.setContentLength(length);
        }
    }

    /**
     * @param exchange 含真实网络连接地址的请求
     * @return 不信任 Forwarded 或浏览器声明的真实客户端地址
     */
    private static String clientAddress(ServerWebExchange exchange) {
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        if (remote == null || remote.getAddress() == null) throw GatewayPolicies.unavailable();
        return remote.getAddress().getHostAddress();
    }
}
