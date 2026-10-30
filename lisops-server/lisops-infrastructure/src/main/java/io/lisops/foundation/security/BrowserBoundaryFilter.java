package io.lisops.foundation.security;

import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/** 约束浏览器 API 的 TLS、精确来源、跨站请求和可信服务来源，并移除外部身份头。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 30)
@ConditionalOnExpression("'${lisops.role}' == 'control-plane' or '${lisops.role}' == 'api-gateway'")
public class BrowserBoundaryFilter extends OncePerRequestFilter {
    private static final Set<String> MUTATING = Set.of("POST", "PUT", "PATCH", "DELETE");
    private final BrowserSecurityProperties properties;
    private final RuntimeProperties runtime;
    private final HandlerExceptionResolver errors;

    /**
     * 注入浏览器来源策略、服务角色和统一异常解析器。
     *
     * @param properties 精确来源、Cookie 策略及外部可信恢复配置
     * @param runtime 当前服务角色、实例和运行边界配置
     * @param errors 将过滤器业务异常转换为统一 HTTP 响应的解析器
     */
    public BrowserBoundaryFilter(BrowserSecurityProperties properties, RuntimeProperties runtime,
                                 @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
        this.properties = properties; this.runtime = runtime; this.errors = errors;
    }

    /**
     * 在业务请求进入控制器前规范路径、验证来源与媒体类型，并包装可信身份边界。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @param response 写入状态、Cookie 或安全响应头的 Servlet 响应
     * @param chain 完成本层校验后应继续执行的 Servlet 过滤链
     * @throws ServletException 后续 Servlet 过滤链执行失败
     * @throws IOException 网络、请求正文或受控资源读取失败
     */
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            String path = ApiRequestPath.canonical(request);
            if (!ApiRequestPath.isApi(path)) { chain.doFilter(request, response); return; }
            if (!properties.localLoopbackHttp() && !request.isSecure() && !path.equals("/api/v1/identity")) throw forbidden();
            validateOrigin(request);
            if (request.getMethod().equals("OPTIONS")) { preflight(request, response); return; }
            requireServiceSource(request, path);
            validateContentType(request);
            response.setHeader("Cache-Control", "no-store");
            String origin = request.getHeader("Origin");
            if (origin != null) cors(response, origin);
            chain.doFilter(new IdentityHeaderRequest(request), response);
        } catch (ApiException rejection) { errors.resolveException(request, response, null, rejection); }
    }

    /**
     * 要求修改请求带有精确允许的 Origin，其它带来源请求也必须匹配允许列表。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @throws ApiException 来源不在精确允许列表，或修改请求没有 Origin
     */
    private void validateOrigin(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin != null && !properties.allowedOrigins().contains(origin)) throw forbidden();
        if (MUTATING.contains(request.getMethod()) && origin == null) throw forbidden();
    }
    /**
     * 要求直达控制面的业务请求携带可信网关服务身份，阻止绕过网关。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @param path 已规范化且移除上下文的业务路径，用于识别公开实例身份例外
     * @throws ApiException 直达控制面的业务请求没有匹配可信服务令牌
     */
    private void requireServiceSource(HttpServletRequest request, String path) {
        if (runtime.role().equals("control-plane") && !path.equals("/api/v1/identity")
                && !SecuritySecrets.equal(properties.serviceToken(), request.getHeader("X-Lisops-Service-Token"))) {
            throw BrowserSessions.anonymous();
        }
    }
    /**
     * 对非空写入请求要求 JSON 媒体类型，拒绝异常或可跨站提交的载荷类型。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @throws ApiException 非空写入请求缺少或不符合 JSON 媒体类型
     */
    private static void validateContentType(HttpServletRequest request) {
        if (Set.of("POST", "PUT", "PATCH").contains(request.getMethod()) && request.getContentLengthLong() != 0) {
            String type = request.getContentType();
            if (type == null) throw forbidden();
            try {
                if (!MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(type))) throw forbidden();
            } catch (InvalidMediaTypeException invalid) { throw forbidden(); }
        }
    }
    /**
     * 仅响应允许来源、方法和头的预检请求，不让预检进入业务控制器。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @param response 写入状态、Cookie 或安全响应头的 Servlet 响应
     * @throws ApiException 预检缺少来源，或请求方法及头不属于允许列表
     */
    private void preflight(HttpServletRequest request, HttpServletResponse response) {
        String origin = request.getHeader("Origin");
        if (origin == null || !Set.of("GET", "POST", "PUT", "PATCH", "DELETE").contains(request.getHeader("Access-Control-Request-Method"))) throw forbidden();
        String requested = request.getHeader("Access-Control-Request-Headers");
        if (requested != null) for (String header : requested.split(",")) {
            if (!Set.of("content-type", "x-csrf-token", "x-request-id").contains(header.trim().toLowerCase(java.util.Locale.ROOT))) throw forbidden();
        }
        cors(response, origin);
        response.setHeader("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE");
        response.setHeader("Access-Control-Allow-Headers", "Content-Type, X-CSRF-Token, X-Request-Id");
        response.setStatus(204);
    }
    /**
     * 写入精确来源和凭据允许头，并按 Origin 区分缓存。
     *
     * @param response 写入状态、Cookie 或安全响应头的 Servlet 响应
     * @param origin 必须精确匹配允许列表的浏览器来源
     */
    private static void cors(HttpServletResponse response, String origin) {
        response.setHeader("Access-Control-Allow-Origin", origin);
        response.setHeader("Access-Control-Allow-Credentials", "true");
        response.addHeader("Vary", "Origin");
    }
    /**
     * 统一返回浏览器边界拒绝错误，不公开具体校验差异。
     *
     * @return 固定 BROWSER_REJECTED 禁止访问异常，尚未抛出
     */
    private static ApiException forbidden() { return new ApiException("BROWSER_REJECTED", "请求安全校验失败", HttpStatus.FORBIDDEN); }
}
