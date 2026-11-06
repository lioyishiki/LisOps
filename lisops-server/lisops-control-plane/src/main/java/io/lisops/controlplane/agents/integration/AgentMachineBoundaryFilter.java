package io.lisops.controlplane.agents.integration;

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

/** 在控制面入口校验机器请求的传输、服务身份和请求体边界。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE+25)
public class AgentMachineBoundaryFilter extends OncePerRequestFilter {
    private final AgentServiceProperties properties;
    private final HandlerExceptionResolver errors;
    /**
     * 注入机器通信安全配置和统一异常响应解析器。
     *
     * @param properties 探针内部服务身份与传输安全配置
     * @param errors 将边界异常映射为统一 HTTP 响应的解析器
     */
    public AgentMachineBoundaryFilter(AgentServiceProperties properties,@Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
        this.properties=properties; this.errors=errors;
    }
    /**
     * 仅对探针机器路由应用安全校验与流式请求体限长，并禁止缓存响应。
     *
     * @param request 当前 Servlet 请求，用于读取路径、身份和浏览器证明
     * @param response 当前 Servlet 响应，用于写入 Cookie、安全响应头或错误状态
     * @param chain 安全边界校验通过后调用的下游 Servlet 过滤器链
     * @throws ServletException 下游 Servlet 过滤器或处理器执行失败
     * @throws IOException 读取受限请求体或写入响应失败
     */
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain) throws ServletException,IOException {
        try {
            String path=ApiRequestPath.canonical(request);
            if (!path.startsWith("/agent/v1/") && !path.startsWith("/internal/agent/v1/")
                    && !path.startsWith("/internal/tasks/v1/")) { chain.doFilter(request,response); return; }
            requireBoundary(request,path);
            response.setHeader("Cache-Control","no-store");
            chain.doFilter(new BoundedServletRequest(request,bodyLimit(path)),response);
        } catch (ApiException denied) { errors.resolveException(request,response,null,denied); }
    }
    /**
     * 强制 TLS、单一服务身份和无浏览器来源的 JSON POST；明文仅允许显式内部回环。
     *
     * @param request 当前 Servlet 请求，用于读取路径、身份和浏览器证明
     * @param path 当前已规范校验的请求路径
     * @throws ApiException 传输、内部服务身份、浏览器来源或 JSON POST 请求边界不满足要求
     */
    private void requireBoundary(HttpServletRequest request,String path) {
        boolean internal=path.startsWith("/internal/");
        boolean loopback=Set.of("127.0.0.1","::1","0:0:0:0:0:0:0:1").contains(request.getRemoteAddr());
        if (!request.isSecure() && !(internal && properties.internalHttpLoopback() && loopback)) throw rejected();
        if (request.getHeader("Origin")!=null) throw rejected();
        if (internal && (java.util.Collections.list(request.getHeaders("X-Lisops-Agent-Service-Token")).size()!=1
                || !SecuritySecrets.equal(properties.serviceToken(),request.getHeader("X-Lisops-Agent-Service-Token")))) throw rejected();
        if (!request.getMethod().equals("POST") || request.getQueryString()!=null || request.getContentLengthLong()>bodyLimit(path)
                || request.getContentType()==null) throw rejected();
        try {
            if (!MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(request.getContentType()))) throw rejected();
        } catch (org.springframework.http.InvalidMediaTypeException invalid) { throw rejected(); }
    }
    /**
     * 指标内部转发额外包含可信连接字段，其余机器请求保留原有小正文限制。
     * @param path 已规范化的入口路径
     * @return 覆盖分块请求的流式字节上限
     */
    private static int bodyLimit(String path) {
        return path.equals("/internal/agent/v1/metrics/batches") || path.equals("/internal/agent/v1/metrics/discards") ? 270336 : 65536;
    }
    /**
     * 对机器请求边界失败返回固定拒绝错误，不回显身份材料。
     *
     * @return 错误码为 {@code AGENT_REQUEST_REJECTED} 的业务异常对象，由调用方决定何时抛出
     */
    private static ApiException rejected() { return new ApiException("AGENT_REQUEST_REJECTED","探针请求安全校验失败",HttpStatus.FORBIDDEN); }
}
