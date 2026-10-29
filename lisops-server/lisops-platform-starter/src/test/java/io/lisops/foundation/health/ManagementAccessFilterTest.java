package io.lisops.foundation.health;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.TraceFilter;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.observability.TracePropagation;
import io.lisops.foundation.observability.TracingTestSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** 验证内部诊断身份与探针服务身份独立，防止管理凭据混用。 */
class ManagementAccessFilterTest {
    private final String token = "diagnostic-test-identity-0123456789";
    private final ManagementAccessFilter filter = new ManagementAccessFilter(
            new DependencyProperties(null, null, null, null, null, token), new ObjectMapper());

    /**
     * 验证探针服务令牌不能替代内部诊断令牌访问管理入口。
     *
     * @throws Exception 追踪与管理过滤链执行失败
     */
    @Test void internalDiagnosticsStillRequireTheirOwnCredential() throws Exception {
        for (String path : List.of("/internal/diagnostics", "/internal/actuator/health", "/internal/unknown")) {
            var request = new MockHttpServletRequest("GET", path);
            request.addHeader("X-Lisops-Agent-Service-Token", "service-test-identity-0123456789");
            var response = new MockHttpServletResponse();
            filtered(request, response, (incoming, outgoing) -> fail("diagnostics require diagnostic identity"));
            assertEquals(401, response.getStatus());
        }
    }

    /**
     * 验证有效诊断令牌能放行一次管理请求。
     *
     * @throws Exception 追踪与管理过滤链执行失败
     */
    @Test void validDiagnosticCredentialCanReachManagement() throws Exception {
        var request = new MockHttpServletRequest("GET", "/internal/diagnostics");
        request.addHeader("X-Lisops-Diagnostic-Token", token);
        var calls = new AtomicInteger();
        filtered(request, new MockHttpServletResponse(), (incoming, outgoing) -> calls.incrementAndGet());
        assertEquals(1, calls.get());
    }

    /**
     * 验证探针内部路径交由其专用机器过滤器处理，不被诊断过滤器抢占。
     *
     * @throws Exception 追踪与管理过滤链执行失败
     */
    @Test void agentInternalPathsUseTheirDedicatedServiceBoundary() throws Exception {
        for (String path : List.of("/internal/agent/v1/register", "/internal/agent/v1/probe/local")) {
            var request = new MockHttpServletRequest("POST", path);
            var calls = new AtomicInteger();
            filtered(request, new MockHttpServletResponse(), (incoming, outgoing) -> calls.incrementAndGet());
            assertEquals(1, calls.get());
        }
    }

    /**
     * 按实际顺序组合追踪及管理过滤器，确保错误响应有请求上下文。
     *
     * @param request 用于重现路径、头或请求体边界的模拟请求
     * @param response 用于观察过滤器状态及安全头的模拟响应
     * @param chain 完成本层校验后应继续执行的 Servlet 过滤链
     * @throws Exception 追踪与管理过滤链执行失败
     */
    private void filtered(MockHttpServletRequest request, MockHttpServletResponse response, FilterChain chain) throws Exception {
        var runtime = new RuntimeProperties("agent-gateway", "test-instance", "test", null, null, null);
        var metrics = new SimpleMeterRegistry();
        try (var telemetry = TracingTestSupport.sdk()) {
            new TraceFilter(runtime, metrics, new TracePropagation(telemetry)).doFilter(request, response,
                    (incoming, outgoing) -> filter.doFilter(incoming, outgoing, chain));
        } finally {
            metrics.close();
        }
    }
}
