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

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 30)
@ConditionalOnExpression("'${lisops.role}' == 'control-plane' or '${lisops.role}' == 'api-gateway'")
public class BrowserBoundaryFilter extends OncePerRequestFilter {
    private static final Set<String> MUTATING = Set.of("POST", "PUT", "PATCH", "DELETE");
    private final BrowserSecurityProperties properties;
    private final RuntimeProperties runtime;
    private final HandlerExceptionResolver errors;

    public BrowserBoundaryFilter(BrowserSecurityProperties properties, RuntimeProperties runtime,
                                 @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
        this.properties = properties; this.runtime = runtime; this.errors = errors;
    }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) { return !request.getRequestURI().startsWith("/api/v1/"); }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            if (!properties.localLoopbackHttp() && !request.isSecure() && !request.getRequestURI().equals("/api/v1/identity")) throw forbidden();
            validateOrigin(request);
            if (request.getMethod().equals("OPTIONS")) { preflight(request, response); return; }
            requireServiceSource(request);
            validateContentType(request);
            response.setHeader("Cache-Control", "no-store");
            String origin = request.getHeader("Origin");
            if (origin != null) cors(response, origin);
            chain.doFilter(new IdentityHeaderRequest(request), response);
        } catch (ApiException rejection) { errors.resolveException(request, response, null, rejection); }
    }

    private void validateOrigin(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin != null && !properties.allowedOrigins().contains(origin)) throw forbidden();
        if (MUTATING.contains(request.getMethod()) && origin == null) throw forbidden();
    }
    private void requireServiceSource(HttpServletRequest request) {
        if (runtime.role().equals("control-plane") && !request.getRequestURI().equals("/api/v1/identity")
                && !SecuritySecrets.equal(properties.serviceToken(), request.getHeader("X-Lisops-Service-Token"))) {
            throw BrowserSessions.anonymous();
        }
    }
    private static void validateContentType(HttpServletRequest request) {
        if (Set.of("POST", "PUT", "PATCH").contains(request.getMethod()) && request.getContentLengthLong() != 0) {
            String type = request.getContentType();
            if (type == null) throw forbidden();
            try {
                if (!MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(type))) throw forbidden();
            } catch (InvalidMediaTypeException invalid) { throw forbidden(); }
        }
    }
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
    private static void cors(HttpServletResponse response, String origin) {
        response.setHeader("Access-Control-Allow-Origin", origin);
        response.setHeader("Access-Control-Allow-Credentials", "true");
        response.addHeader("Vary", "Origin");
    }
    private static ApiException forbidden() { return new ApiException("BROWSER_REJECTED", "请求安全校验失败", HttpStatus.FORBIDDEN); }
}
