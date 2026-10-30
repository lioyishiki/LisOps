package io.lisops.apigateway.security;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.integration.DependencyProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** 以独立诊断身份保护网关内部管理入口，不将诊断凭据解释为业务身份。 */
@Order(20)
public final class GatewayManagementAccessFilter implements WebFilter {
    private final byte[] expected;

    /**
     * 读取独立诊断凭据，不复用浏览器或服务调用身份。
     *
     * @param dependencies 外部注入的独立内部诊断令牌
     */
    public GatewayManagementAccessFilter(DependencyProperties dependencies) {
        expected = dependencies.diagnosticToken().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 以恒定时间比较校验内部管理请求，探针专用身份路径保留原边界。
     *
     * @param exchange 当前响应式请求与响应
     * @param chain 后续官方过滤链
     * @return 经过诊断身份验证的请求
     */
    @Override public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        return Mono.defer(() -> {
            String path = exchange.getRequest().getPath().pathWithinApplication().value();
            if (!path.startsWith("/internal/") || path.startsWith("/internal/agent/v1/")) return chain.filter(exchange);
            String supplied = exchange.getRequest().getHeaders().getFirst("X-Lisops-Diagnostic-Token");
            if (supplied == null) supplied = exchange.getRequest().getHeaders().getFirst("Authorization");
            if (supplied != null && supplied.startsWith("Bearer ")) supplied = supplied.substring(7);
            if (supplied == null || !MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8))) {
                return Mono.error(new ApiException("UNAUTHENTICATED", "需要内部身份", HttpStatus.UNAUTHORIZED));
            }
            return chain.filter(exchange);
        });
    }
}
