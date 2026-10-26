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

/** 在 WebSocket 握手边界要求 TLS、唯一身份头和控制面认证。 */
public final class AgentHandshakeInterceptor implements HandshakeInterceptor {
    private final AgentCredentialVerifier credentials;
    private final GatewayMetrics metrics;
    /** 绑定凭据验证器和握手拒绝指标。 */
    public AgentHandshakeInterceptor(AgentCredentialVerifier credentials, GatewayMetrics metrics) {
        this.credentials = credentials; this.metrics = metrics;
    }
    /** 拒绝明文或重复身份头；认证成功后把连接上下文交给套接字处理器。 */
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
    /** 满足握手回调契约；资源由建立连接或失败请求各自负责，无额外握手状态。 */
    @Override public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                          WebSocketHandler handler, Exception failure) {}
}
