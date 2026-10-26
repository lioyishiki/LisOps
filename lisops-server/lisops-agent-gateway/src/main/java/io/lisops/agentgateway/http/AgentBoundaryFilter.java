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

/** 区分外部探针与内部服务入口，拒绝浏览器来源、URL 凭据及不可信内部身份。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 25)
public final class AgentBoundaryFilter extends OncePerRequestFilter {
    private final AgentServiceProperties properties;
    private final HandlerExceptionResolver errors;
    /**
     * 注入专用服务配置和异常解析器，使过滤器错误遵循统一响应契约。
     *
     * @param properties 探针内部专用服务身份及回环传输配置
     * @param errors 将过滤器业务异常转换为统一 HTTP 响应的解析器
     */
    public AgentBoundaryFilter(AgentServiceProperties properties, @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
        this.properties = properties; this.errors = errors;
    }

    /**
     * 规范化路径后施加机器请求边界，内部请求另加服务身份与流式请求体上限。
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
            if (!path.startsWith("/agent") && !path.startsWith("/internal/agent")) { chain.doFilter(request, response); return; }
            requireMachineRequest(request);
            if (path.startsWith("/agent/")) requireMachineTls(request);
            else { requireInternalIdentity(request); request = new BoundedServletRequest(request, 8192); }
            response.setHeader("Cache-Control", "no-store");
            chain.doFilter(request, response);
        } catch (ApiException rejected) { errors.resolveException(request, response, null, rejected); }
    }

    /**
     * 拒绝查询串和 Origin，避免凭据进入 URL 或浏览器跨站通道。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @throws ApiException 机器请求携带查询串或浏览器 Origin
     */
    private static void requireMachineRequest(HttpServletRequest request) {
        if (request.getQueryString() != null || request.getHeader("Origin") != null) throw forbidden();
    }
    /**
     * 要求外部探针使用实际 TLS 连接，禁止明文机器入口。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @throws ApiException 外部探针请求没有使用实际 TLS 连接
     */
    private static void requireMachineTls(HttpServletRequest request) {
        if (!request.isSecure()) throw new ApiException("AGENT_TLS_REQUIRED", "探针连接必须使用 TLS", HttpStatus.FORBIDDEN);
    }
    /**
     * 验证内部 TLS 或显式回环例外，并要求恰好一个专用服务令牌。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @throws ApiException 内部传输不可信，或专用服务身份缺失、重复或不匹配
     */
    private void requireInternalIdentity(HttpServletRequest request) {
        boolean loopback = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1").contains(request.getRemoteAddr());
        if (!request.isSecure() && !(properties.internalHttpLoopback() && loopback)) throw forbidden();
        if (Collections.list(request.getHeaders("X-Lisops-Agent-Service-Token")).size() != 1
                || !SecuritySecrets.equal(properties.serviceToken(), request.getHeader("X-Lisops-Agent-Service-Token"))) throw forbidden();
    }
    /**
     * 创建统一机器入口拒绝错误，隐藏具体身份差异。
     *
     * @return 固定 AGENT_BOUNDARY_REJECTED 禁止访问异常，尚未抛出
     */
    private static ApiException forbidden() { return new ApiException("AGENT_BOUNDARY_REJECTED", "探针请求安全校验失败", HttpStatus.FORBIDDEN); }

}
