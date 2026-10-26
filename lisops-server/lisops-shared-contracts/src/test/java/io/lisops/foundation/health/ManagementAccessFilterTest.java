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

class ManagementAccessFilterTest {
    private final String token = "diagnostic-test-identity-0123456789";
    private final ManagementAccessFilter filter = new ManagementAccessFilter(
            new DependencyProperties(null, null, null, null, null, token), new ObjectMapper());

    @Test void internalDiagnosticsStillRequireTheirOwnCredential() throws Exception {
        for (String path : List.of("/internal/diagnostics", "/internal/actuator/health", "/internal/unknown")) {
            var request = new MockHttpServletRequest("GET", path);
            request.addHeader("X-Lisops-Agent-Service-Token", "service-test-identity-0123456789");
            var response = new MockHttpServletResponse();
            filtered(request, response, (incoming, outgoing) -> fail("diagnostics require diagnostic identity"));
            assertEquals(401, response.getStatus());
        }
    }

    @Test void validDiagnosticCredentialCanReachManagement() throws Exception {
        var request = new MockHttpServletRequest("GET", "/internal/diagnostics");
        request.addHeader("X-Lisops-Diagnostic-Token", token);
        var calls = new AtomicInteger();
        filtered(request, new MockHttpServletResponse(), (incoming, outgoing) -> calls.incrementAndGet());
        assertEquals(1, calls.get());
    }

    @Test void agentInternalPathsUseTheirDedicatedServiceBoundary() throws Exception {
        for (String path : List.of("/internal/agent/v1/register", "/internal/agent/v1/probe/local")) {
            var request = new MockHttpServletRequest("POST", path);
            var calls = new AtomicInteger();
            filtered(request, new MockHttpServletResponse(), (incoming, outgoing) -> calls.incrementAndGet());
            assertEquals(1, calls.get());
        }
    }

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
