package io.lisops.agentgateway.auth;

import io.lisops.agentgateway.connection.AgentSocketHandler;
import io.lisops.agentgateway.connection.GatewayMetrics;
import io.lisops.foundation.http.ApiException;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

public final class AgentHandshakeInterceptor implements HandshakeInterceptor {
    private final AgentCredentialVerifier credentials;
    private final GatewayMetrics metrics;
    public AgentHandshakeInterceptor(AgentCredentialVerifier credentials, GatewayMetrics metrics) {
        this.credentials = credentials; this.metrics = metrics;
    }
    @Override public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                             WebSocketHandler handler, Map<String, Object> attributes) {
        try {
            if (!"https".equals(request.getURI().getScheme()) || request.getHeaders().getOrEmpty("Authorization").size() != 1
                    || request.getHeaders().getOrEmpty("X-Lisops-Agent-Id").size() != 1) {
                response.setStatusCode(HttpStatus.UNAUTHORIZED); metrics.rejected("HANDSHAKE_REJECTED"); return false;
            }
            attributes.put(AgentSocketHandler.AUTHENTICATION, credentials.authenticate(
                    request.getHeaders().getFirst("X-Lisops-Agent-Id"), request.getHeaders().getFirst("Authorization")));
            return true;
        } catch (ApiException rejected) {
            response.setStatusCode(rejected.status()); metrics.rejected("HANDSHAKE_REJECTED"); return false;
        }
    }
    @Override public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                          WebSocketHandler handler, Exception failure) {}
}
