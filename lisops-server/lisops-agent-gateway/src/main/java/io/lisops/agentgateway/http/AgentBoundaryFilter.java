package io.lisops.agentgateway.http;

import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.http.BoundedServletRequest;
import io.lisops.foundation.security.ApiRequestPath;
import io.lisops.foundation.security.SecuritySecrets;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 25)
public final class AgentBoundaryFilter extends OncePerRequestFilter {
    private final AgentServiceProperties properties;
    private final HandlerExceptionResolver errors;
    public AgentBoundaryFilter(AgentServiceProperties properties, @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
        this.properties = properties; this.errors = errors;
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            String path = ApiRequestPath.canonical(request);
            if (!path.startsWith("/agent") && !path.startsWith("/internal/agent")) { chain.doFilter(request, response); return; }
            requireMachineRequest(request);
            if (path.startsWith("/agent/")) requireMachineTls(request);
            else { requireInternalIdentity(request); request = new BoundedServletRequest(request, 8192); }
            response.setHeader("Cache-Control", "no-store");
            chain.doFilter(request, response);
        } catch (ApiException rejected) { errors.resolveException(request, response, null, rejected); }
    }

    private static void requireMachineRequest(HttpServletRequest request) {
        if (request.getQueryString() != null || request.getHeader("Origin") != null) throw forbidden();
    }
    private static void requireMachineTls(HttpServletRequest request) {
        if (!request.isSecure()) throw new ApiException("AGENT_TLS_REQUIRED", "探针连接必须使用 TLS", HttpStatus.FORBIDDEN);
    }
    private void requireInternalIdentity(HttpServletRequest request) {
        boolean loopback = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1").contains(request.getRemoteAddr());
        if (!request.isSecure() && !(properties.internalHttpLoopback() && loopback)) throw forbidden();
        if (Collections.list(request.getHeaders("X-Lisops-Agent-Service-Token")).size() != 1
                || !SecuritySecrets.equal(properties.serviceToken(), request.getHeader("X-Lisops-Agent-Service-Token"))) throw forbidden();
    }
    private static ApiException forbidden() { return new ApiException("AGENT_BOUNDARY_REJECTED", "探针请求安全校验失败", HttpStatus.FORBIDDEN); }

}
