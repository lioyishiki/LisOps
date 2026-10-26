package io.lisops.foundation.security;

import static org.junit.jupiter.api.Assertions.*;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.ModelAndView;

/** 验证跨站修改、直连控制面和不可信身份头都受统一浏览器边界限制。 */
class BrowserBoundaryFilterTest {
    /**
     * 验证缺失或近似伪造 Origin 的修改请求没有业务副作用。
     *
     * @throws Exception 浏览器边界过滤链调用失败
     */
    @Test void missingOrSimilarOriginCannotReachMutation() throws Exception {
        for (String origin : List.of("missing", "http://localhost.attacker.test:5173")) {
            var request = request("POST");
            if (!origin.equals("missing")) request.addHeader("Origin", origin);
            var response = new MockHttpServletResponse();
            var sideEffects = new AtomicInteger();
            filter("api-gateway").doFilter(request, response, (incoming, outgoing) -> sideEffects.incrementAndGet());
            assertEquals(403, response.getStatus());
            assertEquals(0, sideEffects.get());
        }
    }
    /**
     * 验证直连控制面需要服务身份且外部用户角色头被移除。
     *
     * @throws Exception 浏览器边界过滤链调用失败
     */
    @Test void directControlPlaneRequiresTrustedServiceAndExternalIdentityHeadersAreRemoved() throws Exception {
        var request = request("GET");
        var rejected = new MockHttpServletResponse();
        filter("control-plane").doFilter(request, rejected, (incoming, outgoing) -> fail("untrusted direct request entered controller"));
        assertEquals(401, rejected.getStatus());
        request.addHeader("X-Lisops-Service-Token", "x".repeat(32));
        request.addHeader("X-User-Id", "forged-admin");
        request.addHeader("X-Roles", "ADMIN");
        var accepted = new MockHttpServletResponse();
        filter("control-plane").doFilter(request, accepted, (incoming, outgoing) -> {
            var wrapped = (jakarta.servlet.http.HttpServletRequest) incoming;
            assertNull(wrapped.getHeader("X-User-Id"));
            assertNull(wrapped.getHeader("X-Roles"));
        });
        assertEquals(200, accepted.getStatus());
    }
    /**
     * 验证预检只放行精确来源及允许头，并且不进入控制器。
     *
     * @throws Exception 浏览器边界过滤链调用失败
     */
    @Test void preflightOnlyReturnsExactRegisteredOriginAndKnownHeaders() throws Exception {
        var request = request("OPTIONS");
        request.addHeader("Origin", "http://localhost:5173");
        request.addHeader("Access-Control-Request-Method", "POST");
        request.addHeader("Access-Control-Request-Headers", "Content-Type, X-CSRF-Token");
        var response = new MockHttpServletResponse();
        filter("api-gateway").doFilter(request, response, (incoming, outgoing) -> fail("preflight entered controller"));
        assertEquals(204, response.getStatus());
        assertEquals("http://localhost:5173", response.getHeader("Access-Control-Allow-Origin"));
        request.removeHeader("Access-Control-Request-Headers");
        request.addHeader("Access-Control-Request-Headers", "X-User-Id");
        var denied = new MockHttpServletResponse();
        filter("api-gateway").doFilter(request, denied, (incoming, outgoing) -> fail());
        assertEquals(403, denied.getStatus());
    }
    /**
     * 构造使用 JSON 媒体类型的主机 API 请求夹具。
     *
     * @param method 夹具请求采用的 HTTP 方法
     * @return 指向主机 API 且采用 JSON 媒体类型的模拟请求
     */
    private static MockHttpServletRequest request(String method) {
        var request = new MockHttpServletRequest(method, "/api/v1/hosts");
        request.setContentType("application/json");
        return request;
    }
    /**
     * 创建指定服务角色的边界过滤器及安全异常状态解析夹具。
     *
     * @param role 允许的服务角色，用于环境隔离的注册或测试配置
     * @return 按指定角色应用精确回环来源及服务令牌的浏览器过滤器夹具
     */
    private static BrowserBoundaryFilter filter(String role) {
        var properties = new BrowserSecurityProperties(List.of("http://localhost:5173"), true, "x".repeat(32), Path.of("."), "key", "key-id");
        return new BrowserBoundaryFilter(properties, new RuntimeProperties(role, "test", "test", null, null, null),
                (request, response, handler, error) -> { response.setStatus(((ApiException) error).status().value()); return new ModelAndView(); });
    }
}
