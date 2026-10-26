package io.lisops.controlplane.agents;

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
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE+25)
public class AgentMachineBoundaryFilter extends OncePerRequestFilter {
    private final AgentServiceProperties properties;
    private final HandlerExceptionResolver errors;
    public AgentMachineBoundaryFilter(AgentServiceProperties properties,@Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
        this.properties=properties; this.errors=errors;
    }
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain) throws ServletException,IOException {
        try {
            String path=ApiRequestPath.canonical(request);
            if (!path.startsWith("/agent/v1/") && !path.startsWith("/internal/agent/v1/")) { chain.doFilter(request,response); return; }
            requireBoundary(request,path);
            response.setHeader("Cache-Control","no-store");
            chain.doFilter(new BoundedServletRequest(request,65536),response);
        } catch (ApiException denied) { errors.resolveException(request,response,null,denied); }
    }
    private void requireBoundary(HttpServletRequest request,String path) {
        boolean internal=path.startsWith("/internal/");
        boolean loopback=Set.of("127.0.0.1","::1","0:0:0:0:0:0:0:1").contains(request.getRemoteAddr());
        if (!request.isSecure() && !(internal && properties.internalHttpLoopback() && loopback)) throw rejected();
        if (request.getHeader("Origin")!=null) throw rejected();
        if (internal && (java.util.Collections.list(request.getHeaders("X-Lisops-Agent-Service-Token")).size()!=1
                || !SecuritySecrets.equal(properties.serviceToken(),request.getHeader("X-Lisops-Agent-Service-Token")))) throw rejected();
        if (!request.getMethod().equals("POST") || request.getQueryString()!=null || request.getContentLengthLong()>65536
                || request.getContentType()==null) throw rejected();
        try {
            if (!MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(request.getContentType()))) throw rejected();
        } catch (org.springframework.http.InvalidMediaTypeException invalid) { throw rejected(); }
    }
    private static ApiException rejected() { return new ApiException("AGENT_REQUEST_REJECTED","探针请求安全校验失败",HttpStatus.FORBIDDEN); }
}
