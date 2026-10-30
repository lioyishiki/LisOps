package io.lisops.apigateway.browser;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR;

import io.lisops.foundation.security.BrowserSecurityProperties;
import java.net.URI;
import java.util.Set;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/** 在官方负载均衡重建 URL 后验证传输协议与本地 HTTP 目标约束。 */
@Component
public final class GatewayTargetPolicyFilter implements GlobalFilter, Ordered {
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]");
    private final BrowserSecurityProperties security;

    /**
     * @param security 生产 TLS 与显式本地回环 HTTP 配置
     */
    public GatewayTargetPolicyFilter(BrowserSecurityProperties security) {
        this.security = security;
    }

    /** @return 紧随官方 ReactiveLoadBalancerClientFilter 的验证顺序 */
    @Override public int getOrder() { return 10151; }

    /**
     * 不重新选择实例或重组路径，保留官方生成的原始 path/query。
     *
     * @param exchange 已由官方负载均衡选择目标的请求
     * @param chain 官方 Reactor Netty 后续转发链
     * @return 符合项目目标边界后才连接的异步结果
     */
    @Override public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        URI target = exchange.getRequiredAttribute(GATEWAY_REQUEST_URL_ATTR);
        String scheme = security.localLoopbackHttp() ? "http" : "https";
        if (!scheme.equals(target.getScheme())
                || security.localLoopbackHttp() && !LOOPBACK_HOSTS.contains(target.getHost())) {
            return Mono.error(GatewayPolicies.unavailable());
        }
        return chain.filter(exchange);
    }
}
