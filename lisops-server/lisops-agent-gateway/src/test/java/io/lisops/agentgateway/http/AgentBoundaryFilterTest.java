package io.lisops.agentgateway.http;

import static org.junit.jupiter.api.Assertions.*;
import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.http.ApiException;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AgentBoundaryFilterTest {
    private static final String SERVICE_TOKEN = "A".repeat(43);

    @Test void machineEdgeNeverAcceptsHttpOrUrlCredentials() throws Exception {
        var filter = filter();
        var plain = request("/agent/v1/connect", false);
        assertRejected(filter, plain);
        var queried = request("/agent/v1/connect", true); queried.setQueryString("credential=secret");
        assertRejected(filter, queried);
        var valid = request("/agent/v1/connect", true);
        var accepted = new AtomicBoolean();
        filter.doFilter(valid, new MockHttpServletResponse(), (incoming, outgoing) -> accepted.set(true));
        assertTrue(accepted.get());
    }

    @Test void nonCanonicalPathsAndBrowserOriginsAreRejected() throws Exception {
        for (String path : new String[]{"/agent/v1;/connect", "/agent/v1//connect", "/agent/v1/%63onnect", "/agent/v1/../connect"})
            assertRejected(filter(), request(path, true));
        var browser = request("/agent/v1/connect", true); browser.addHeader("Origin", "https://console.example.test");
        assertRejected(filter(), browser);
    }

    @Test void internalLoopbackRequiresExactlyOneServiceIdentityAndBoundsBody() throws Exception {
        var absent = request("/internal/agent/v1/probe", false); assertRejected(filter(), absent);
        var duplicate = request("/internal/agent/v1/probe", false);
        duplicate.addHeader("X-Lisops-Agent-Service-Token", SERVICE_TOKEN);
        duplicate.addHeader("X-Lisops-Agent-Service-Token", SERVICE_TOKEN);
        assertRejected(filter(), duplicate);
        var remote = request("/internal/agent/v1/probe", false); remote.setRemoteAddr("192.0.2.1");
        remote.addHeader("X-Lisops-Agent-Service-Token", SERVICE_TOKEN); assertRejected(filter(), remote);
        var oversized = request("/internal/agent/v1/probe", false);
        oversized.addHeader("X-Lisops-Agent-Service-Token", SERVICE_TOKEN); oversized.setContent(new byte[8193]);
        assertThrows(IOException.class, () -> filter().doFilter(oversized, new MockHttpServletResponse(),
                (incoming, outgoing) -> incoming.getInputStream().readAllBytes()));
    }

    @Test void contextPathCannotBypassMachineIdentityOrTls() throws Exception {
        var absent = request("/lisops/internal/agent/v1/probe/local", true);
        absent.setContextPath("/lisops");
        assertRejected(filter(), absent);
        var allowed = request("/lisops/internal/agent/v1/probe/local", true);
        allowed.setContextPath("/lisops");
        allowed.addHeader("X-Lisops-Agent-Service-Token", SERVICE_TOKEN);
        var accepted = new AtomicBoolean();
        filter().doFilter(allowed, new MockHttpServletResponse(), (incoming, outgoing) -> accepted.set(true));
        assertTrue(accepted.get());
        var plainEdge = request("/lisops/agent/v1/connect", false);
        plainEdge.setContextPath("/lisops");
        assertRejected(filter(), plainEdge);
    }

    private static void assertRejected(AgentBoundaryFilter filter, MockHttpServletRequest request) throws Exception {
        var response = new MockHttpServletResponse(); var accepted = new AtomicBoolean();
        filter.doFilter(request, response, (incoming, outgoing) -> accepted.set(true));
        assertFalse(accepted.get()); assertEquals(403, response.getStatus());
    }
    private static AgentBoundaryFilter filter() {
        return new AgentBoundaryFilter(new AgentServiceProperties(SERVICE_TOKEN, true), (request, response, handler, failure) -> {
            response.setStatus(((ApiException) failure).status().value()); return null;
        });
    }
    private static MockHttpServletRequest request(String path, boolean secure) {
        var request = new MockHttpServletRequest("POST", path); request.setSecure(secure); request.setRemoteAddr("127.0.0.1");
        return request;
    }
}
