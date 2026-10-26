package io.lisops.foundation.health;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.TraceFilter;
import io.lisops.foundation.integration.DependencyProperties;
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

    /** 验证探针服务令牌不能替代内部诊断令牌访问管理入口。 */
    @Test void internalDiagnosticsStillRequireTheirOwnCredential() throws Exception {
        for (String path : List.of("/internal/diagnostics", "/internal/actuator/health", "/internal/unknown")) {
            var request = new MockHttpServletRequest("GET", path);
            request.addHeader("X-Lisops-Agent-Service-Token", "service-test-identity-0123456789");
            var response = new MockHttpServletResponse();
            filtered(request, response, (incoming, outgoing) -> fail("diagnostics require diagnostic identity"));
            assertEquals(401, response.getStatus());
        }
    }

    /** 验证有效诊断令牌能放行一次管理请求。 */
    @Test void validDiagnosticCredentialCanReachManagement() throws Exception {
        var request = new MockHttpServletRequest("GET", "/internal/diagnostics");
        request.addHeader("X-Lisops-Diagnostic-Token", token);
        var calls = new AtomicInteger();
        filtered(request, new MockHttpServletResponse(), (incoming, outgoing) -> calls.incrementAndGet());
        assertEquals(1, calls.get());
    }

    /** 验证探针内部路径交由其专用机器过滤器处理，不被诊断过滤器抢占。 */
    @Test void agentInternalPathsUseTheirDedicatedServiceBoundary() throws Exception {
        for (String path : List.of("/internal/agent/v1/register", "/internal/agent/v1/probe/local")) {
            var request = new MockHttpServletRequest("POST", path);
            var calls = new AtomicInteger();
            filtered(request, new MockHttpServletResponse(), (incoming, outgoing) -> calls.incrementAndGet());
            assertEquals(1, calls.get());
        }
    }

    /** 按实际顺序组合追踪及管理过滤器，确保错误响应有请求上下文。 */
    private void filtered(MockHttpServletRequest request, MockHttpServletResponse response, FilterChain chain) throws Exception {
        var runtime = new RuntimeProperties("agent-gateway", "test-instance", "test", null, null, null);
        var metrics = new SimpleMeterRegistry();
        try {
            new TraceFilter(runtime, metrics).doFilter(request, response,
                    (incoming, outgoing) -> filter.doFilter(incoming, outgoing, chain));
        } finally {
            metrics.close();
        }
    }
}
