package io.lisops.apigateway.security;

import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.ApiRequestPath;
import io.lisops.foundation.security.BrowserSecurityProperties;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** 在官方路由前保持浏览器来源、JSON、TLS 和外部身份头安全边界。 */
@Order(Ordered.HIGHEST_PRECEDENCE + 30)
public final class GatewayBrowserBoundaryFilter implements WebFilter {
    private static final Set<String> MUTATING = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final Set<String> BODY_METHODS = Set.of("POST", "PUT", "PATCH");
    private static final Set<String> PREFLIGHT_METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    private static final Set<String> PREFLIGHT_HEADERS = Set.of("content-type", "x-csrf-token", "x-request-id");
    private static final List<String> IDENTITY_PREFIXES = List.of("x-user", "x-role", "x-host", "x-permission", "x-lisops-user", "x-lisops-principal");
    private final BrowserSecurityProperties properties;

    /**
     * 启动时验证精确浏览器来源与回环监听约束。
     *
     * @param properties 精确来源及浏览器安全配置
     * @param runtime 网关实际监听配置
     * @throws IllegalArgumentException 安全配置或本地回环监听不符合约束
     */
    public GatewayBrowserBoundaryFilter(BrowserSecurityProperties properties, RuntimeProperties runtime) {
        properties.validate();
        String listener = runtime.http() == null ? null : runtime.http().host();
        if (properties.localLoopbackHttp() && (listener == null || !Set.of("127.0.0.1", "localhost", "::1", "[::1]").contains(listener))) {
            throw new IllegalArgumentException("Local browser HTTP requires a loopback listener");
        }
        this.properties = properties;
    }

    /**
     * 以订阅期执行安全校验，使拒绝统一进入响应式异常处理。
     *
     * @param exchange 当前响应式请求与响应
     * @param chain 后续官方过滤链
     * @return 通过项目安全边界的请求或统一异常
     */
    @Override public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        return Mono.defer(() -> applyBoundary(exchange, chain));
    }

    /**
     * 先拒绝路径别名，再验证业务 API 的浏览器边界并清除不可信身份头。
     *
     * @param exchange 当前请求
     * @param chain 后续过滤链
     * @return 完成预检或继续业务路由的请求
     */
    private Mono<Void> applyBoundary(ServerWebExchange exchange, WebFilterChain chain) {
        var request = exchange.getRequest();
        String path = ApiRequestPath.canonical(request.getURI().getRawPath(), request.getPath().contextPath().value());
        if (!ApiRequestPath.isApi(path)) return chain.filter(exchange);
        if (!properties.localLoopbackHttp() && !"https".equals(request.getURI().getScheme()) && !path.equals("/api/v1/identity")) throw forbidden();
        validateOrigin(exchange);
        if (request.getMethod().name().equals("OPTIONS")) return preflight(exchange);
        validateContentType(exchange);
        exchange.getResponse().getHeaders().setCacheControl("no-store");
        String origin = request.getHeaders().getFirst(HttpHeaders.ORIGIN);
        if (origin != null) cors(exchange, origin);
        return chain.filter(exchange.mutate().request(request.mutate().headers(GatewayBrowserBoundaryFilter::stripIdentity).build()).build());
    }

    /**
     * 对带来源请求进行精确匹配，并要求修改请求必须声明来源。
     *
     * @param exchange 当前请求
     * @throws ApiException 来源未获准或修改请求缺少来源
     */
    private void validateOrigin(ServerWebExchange exchange) {
        String origin = exchange.getRequest().getHeaders().getFirst(HttpHeaders.ORIGIN);
        if (origin != null && !properties.allowedOrigins().contains(origin)) throw forbidden();
        if (MUTATING.contains(exchange.getRequest().getMethod().name()) && origin == null) throw forbidden();
    }

    /**
     * 对非空写入正文保持 JSON 媒体类型要求，拒绝可跨站提交的格式。
     *
     * @param exchange 当前请求
     * @throws ApiException 非空写入请求媒体类型不是 JSON
     */
    private static void validateContentType(ServerWebExchange exchange) {
        var request = exchange.getRequest();
        if (!BODY_METHODS.contains(request.getMethod().name()) || request.getHeaders().getContentLength() == 0) return;
        try {
            MediaType type = request.getHeaders().getContentType();
            if (type == null || !MediaType.APPLICATION_JSON.isCompatibleWith(type)) throw forbidden();
        } catch (InvalidMediaTypeException invalid) { throw forbidden(); }
    }

    /**
     * 在路由之前完成受限方法和头集合的浏览器预检。
     *
     * @param exchange 当前浏览器预检请求
     * @return 已验证来源、方法及头的无正文预检响应
     * @throws ApiException 请求预检范围超出允许集合
     */
    private static Mono<Void> preflight(ServerWebExchange exchange) {
        var headers = exchange.getRequest().getHeaders();
        String origin = headers.getFirst(HttpHeaders.ORIGIN);
        String method = headers.getFirst(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD);
        if (origin == null || method == null || !PREFLIGHT_METHODS.contains(method)) throw forbidden();
        String requested = headers.getFirst(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS);
        if (requested != null) for (String header : requested.split(",")) {
            if (!PREFLIGHT_HEADERS.contains(header.trim().toLowerCase(Locale.ROOT))) throw forbidden();
        }
        cors(exchange, origin);
        var responseHeaders = exchange.getResponse().getHeaders();
        responseHeaders.set(HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS, "GET, POST, PUT, PATCH, DELETE");
        responseHeaders.set(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS, "Content-Type, X-CSRF-Token, X-Request-Id");
        exchange.getResponse().setStatusCode(HttpStatus.NO_CONTENT);
        return exchange.getResponse().setComplete();
    }

    /**
     * 返回精确允许来源的凭据式跨域响应头。
     *
     * @param exchange 当前响应
     * @param origin 已经匹配精确允许列表的来源
     */
    private static void cors(ServerWebExchange exchange, String origin) {
        var headers = exchange.getResponse().getHeaders();
        headers.set(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, origin);
        headers.set(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS, "true");
        headers.add(HttpHeaders.VARY, "Origin");
    }

    /**
     * 清除浏览器伪造的用户、角色及资源权限头，仅保留后端权威身份裁决。
     *
     * @param headers 即将转交官方路由的可变头集合
     */
    private static void stripIdentity(HttpHeaders headers) {
        for (String name : new ArrayList<>(headers.keySet())) {
            String lowered = name.toLowerCase(Locale.ROOT);
            if (IDENTITY_PREFIXES.stream().anyMatch(lowered::startsWith)) headers.remove(name);
        }
    }

    /** @return 不公开具体安全判定差异的固定拒绝异常 */
    private static ApiException forbidden() {
        return new ApiException("BROWSER_REJECTED", "请求安全校验失败", HttpStatus.FORBIDDEN);
    }
}
