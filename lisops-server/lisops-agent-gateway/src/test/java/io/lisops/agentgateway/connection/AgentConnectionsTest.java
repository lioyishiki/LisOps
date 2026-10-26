package io.lisops.agentgateway.connection;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.agentgateway.auth.AgentControlClient;
import io.lisops.agentgateway.auth.AgentCredentialVerifier.AuthenticatedConnection;
import io.lisops.agentgateway.protocol.ProtocolFailure;
import io.lisops.agentgateway.protocol.AgentEnvelope;
import io.lisops.foundation.http.ApiException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.TextMessage;

class AgentConnectionsTest {
    @Test void staleAllocationCannotRegisterRouteOrEmitReady() throws Exception {
        var control = mock(AgentControlClient.class); var routes = mock(RouteLeaseRepository.class);
        var connections = connections(control, routes); var socket = socket("stale");
        var authentication = authentication(1);
        when(control.valid(authentication.route(), authentication.credential())).thenReturn(false);
        try {
            connections.open(socket, authentication);
            verify(routes, never()).register(any()); verify(socket, never()).sendMessage(any());
            verify(socket).close(any()); assertThrows(ProtocolFailure.class, () -> connections.session("stale"));
        } finally { connections.close(); }
    }

    @Test void epochChangingDuringRouteRegistrationFailsClosedBeforeReady() throws Exception {
        var control = mock(AgentControlClient.class); var routes = mock(RouteLeaseRepository.class);
        var connections = connections(control, routes); var socket = socket("raced");
        var authentication = authentication(1);
        when(control.valid(authentication.route(), authentication.credential())).thenReturn(true, false);
        when(routes.register(authentication.route())).thenReturn(true);
        try {
            connections.open(socket, authentication);
            verify(routes).register(authentication.route()); verify(routes).release(authentication.route());
            verify(socket, never()).sendMessage(any()); verify(socket).close(any());
        } finally { connections.close(); }
    }

    @Test void delayedOlderConnectionNeverClosesNewerLocalSession() throws Exception {
        var control = mock(AgentControlClient.class); var routes = mock(RouteLeaseRepository.class);
        var connections = connections(control, routes);
        var newer = socket("newer"); var older = socket("older");
        var newAuthentication = authentication(2); var oldAuthentication = authentication(1);
        when(control.valid(any(), anyString())).thenReturn(true);
        when(routes.register(any())).thenReturn(true);
        try {
            connections.open(newer, newAuthentication); connections.open(older, oldAuthentication);
            assertNotNull(connections.session("newer")); verify(newer, never()).close(any());
        } finally { connections.close(); }
    }

    @Test void responseAfterPgEpochOrCredentialChangesCannotReturnProbeSuccess() throws Exception {
        var control = mock(AgentControlClient.class); var routes = mock(RouteLeaseRepository.class);
        var connections = connections(control, routes); var socket = socket("pending-probe");
        var authentication = authentication(1); var json = new ObjectMapper();
        when(control.valid(any(), anyString())).thenReturn(true, true, true, false);
        when(routes.register(any())).thenReturn(true); when(routes.isCurrent(any())).thenReturn(true);
        doAnswer(invocation -> {
            var outgoing = json.readTree(((TextMessage) invocation.getArgument(0)).getPayload());
            if (!"PROBE_REQUEST".equals(outgoing.path("type").asText())) return null;
            var payload = json.createObjectNode().put("nonce", "probe-nonce").put("platform", "windows-amd64")
                    .put("hostname", "host").put("agentVersion", "0.1.0");
            payload.putArray("capabilities").add("BASIC_INFO").add("HEARTBEAT");
            var response = new AgentEnvelope(1, "response-1", "agent-1", 1, 1, outgoing.path("messageId").asText(),
                    "PROBE_RESPONSE", Instant.now().toString(), payload);
            connections.receive("pending-probe", response, json.writeValueAsString(response));
            return null;
        }).when(socket).sendMessage(any());
        try {
            connections.open(socket, authentication);
            assertEquals("AGENT_OFFLINE", assertThrows(ApiException.class, () -> connections.probe(authentication.route(), "probe-nonce")).code());
        } finally { connections.close(); }
    }

    private static AgentConnections connections(AgentControlClient control, RouteLeaseRepository routes) {
        return new AgentConnections(control, routes, new ObjectMapper(), new GatewayMetrics(new SimpleMeterRegistry()));
    }
    private static AuthenticatedConnection authentication(long epoch) {
        return new AuthenticatedConnection(new AgentRoute("agent-1", "gateway-a", UUID.randomUUID().toString(),
                Long.toString(epoch), Instant.now().plusSeconds(30).toString(), "A".repeat(43)), "credential");
    }
    private static WebSocketSession socket(String id) {
        var socket = mock(WebSocketSession.class); when(socket.getId()).thenReturn(id); when(socket.isOpen()).thenReturn(true);
        return socket;
    }
}
