package io.lisops.foundation.health;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.integration.DependencyProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 保护内部诊断入口，使用独立诊断身份并排除另有机器身份边界的探针服务。 */
@Component
@Order(20)
public class ManagementAccessFilter extends OncePerRequestFilter {
    private final byte[] expected;
    private final ObjectMapper json;

    /**
     * 读取诊断令牌字节并绑定统一 JSON 响应编码器。
     *
     * @param dependencies 外部依赖地址、身份及有界超时配置
     * @param json 项目使用的 JSON 编码器；严格边界按需复制配置
     */
    public ManagementAccessFilter(DependencyProperties dependencies, ObjectMapper json) {
        expected = dependencies.diagnosticToken().getBytes(StandardCharsets.UTF_8); this.json = json;
    }

    /**
     * 只拦截内部管理路径；探针内部路径留给专用服务身份过滤器。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @return 请求不属于内部管理路径，或由专用探针服务边界负责时为 true
     */
    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        // 探针服务使用独立身份边界，诊断凭据不能据此获得服务调用权限。
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (path.startsWith("/internal/agent/v1/") || path.startsWith("/internal/tasks/v1/")) return true;
        return !request.getServletPath().startsWith("/internal/")
                && !request.getRequestURI().startsWith("/internal/");
    }

    /**
     * 以恒定时间字节比较验证诊断令牌，未认证时返回统一内部身份错误。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @param response 写入状态、Cookie 或安全响应头的 Servlet 响应
     * @param chain 完成本层校验后应继续执行的 Servlet 过滤链
     * @throws IOException 网络、请求正文或受控资源读取失败
     * @throws ServletException 后续 Servlet 过滤链执行失败
     */
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                             FilterChain chain) throws IOException, ServletException {
        String supplied = request.getHeader("X-Lisops-Diagnostic-Token");
        if (supplied == null) supplied = request.getHeader("Authorization");
        if (supplied != null && supplied.startsWith("Bearer ")) supplied = supplied.substring(7);
        if (supplied != null && MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8))) {
            chain.doFilter(request, response); return;
        }
        response.setStatus(401); response.setContentType("application/json");
        json.writeValue(response.getOutputStream(), ApiResponse.failure("UNAUTHENTICATED", "需要内部身份"));
    }
}
