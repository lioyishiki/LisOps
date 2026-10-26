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
    /**
     * 绑定凭据验证器和握手拒绝指标。
     *
     * @param credentials 握手阶段的探针身份和连接代次验证器
     * @param metrics 探针连接、心跳及固定拒绝原因的指标出口
     */
    public AgentHandshakeInterceptor(AgentCredentialVerifier credentials, GatewayMetrics metrics) {
        this.credentials = credentials; this.metrics = metrics;
    }
    /**
     * 拒绝明文或重复身份头；认证成功后把连接上下文交给套接字处理器。
     *
     * @param request 尚未升级为 WebSocket 的握手请求
     * @param response 握手阶段可写入拒绝状态的 HTTP 响应
     * @param handler 握手目标 WebSocket 处理器，认证结果通过属性表传递
     * @param attributes 握手与套接字建立回调之间传递认证上下文的属性表
     * @return 完成 TLS、唯一身份头和控制面认证时为 true；拒绝时为 false 且响应已设置状态
     */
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
    /**
     * 满足握手回调契约；资源由建立连接或失败请求各自负责，无额外握手状态。
     *
     * @param request 尚未升级为 WebSocket 的握手请求
     * @param response 握手阶段可写入拒绝状态的 HTTP 响应
     * @param handler 握手目标 WebSocket 处理器，认证结果通过属性表传递
     * @param failure 框架回调报告的异常；可为空表示握手未发生异常
     */
    @Override public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                          WebSocketHandler handler, Exception failure) {}
}
