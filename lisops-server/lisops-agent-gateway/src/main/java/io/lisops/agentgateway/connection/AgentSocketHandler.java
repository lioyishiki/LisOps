package io.lisops.agentgateway.connection;

import io.lisops.agentgateway.auth.AgentCredentialVerifier.AuthenticatedConnection;
import io.lisops.agentgateway.protocol.ProtocolFailure;
import io.lisops.agentgateway.protocol.VersionRouter;
import io.lisops.foundation.http.ApiException;
import java.io.IOException;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import org.springframework.web.socket.adapter.standard.StandardWebSocketSession;

/** 适配 Spring WebSocket 事件，将协议处理结果转换为受控连接关闭及指标。 */
@Component
public final class AgentSocketHandler extends AbstractWebSocketHandler {
    public static final String AUTHENTICATION = AgentSocketHandler.class.getName() + ".authentication";
    private final AgentConnections connections;
    private final VersionRouter protocol;
    private final GatewayMetrics metrics;
    /**
     * 注入连接管理、协议解析和指标组件，统一 WebSocket 事件处理。
     *
     * @param connections 管理本实例套接字和异步探测的连接组件
     * @param protocol 严格执行探针版本和载荷契约的解析器
     * @param metrics 探针连接、心跳及固定拒绝原因的指标出口
     */
    public AgentSocketHandler(AgentConnections connections, VersionRouter protocol, GatewayMetrics metrics) {
        this.connections = connections; this.protocol = protocol; this.metrics = metrics;
    }

    /**
     * 设置发送超时并接管握手身份；开连失败时清理会话。
     *
     * @param socket 当前 WebSocket 连接，归属身份已由握手层建立
     * @throws IOException 网络、请求正文或受控资源读取失败
     */
    @Override public void afterConnectionEstablished(WebSocketSession socket) throws IOException {
        if (socket instanceof StandardWebSocketSession standard) {
            // 限制 Tomcat 同步发送阻塞时间，避免连接关闭超过资源清理预算。
            standard.getNativeSession().getUserProperties().put("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT", 5000L);
        }
        try { connections.open(socket, (AuthenticatedConnection) socket.getAttributes().remove(AUTHENTICATION)); }
        catch (ApiException unavailable) { connections.terminate(socket.getId(), "DEPENDENCY_UNAVAILABLE"); }
        catch (IOException failed) { connections.terminate(socket.getId(), "TRANSPORT_FAILURE"); throw failed; }
    }

    /**
     * 累计分片后严格解析和分派；协议、依赖或传输失败均关闭当前连接。
     *
     * @param socket 当前 WebSocket 连接，归属身份已由握手层建立
     * @param frame 当前收到的 WebSocket 文本帧，可能尚非消息末帧
     */
    @Override protected void handleTextMessage(WebSocketSession socket, TextMessage frame) {
        try {
            String serialized = connections.session(socket.getId()).frame(frame);
            if (serialized != null) connections.receive(socket.getId(), protocol.incoming(serialized), serialized);
        } catch (ProtocolFailure invalid) {
            metrics.rejected(invalid.code()); connections.terminate(socket.getId(), invalid.code());
        } catch (ApiException unavailable) {
            metrics.rejected("DEPENDENCY_UNAVAILABLE"); connections.terminate(socket.getId(), "DEPENDENCY_UNAVAILABLE");
        } catch (IOException failed) {
            metrics.rejected("TRANSPORT_FAILURE"); connections.terminate(socket.getId(), "TRANSPORT_FAILURE");
        }
    }

    /**
     * 拒绝协议未定义的二进制消息并释放连接。
     *
     * @param socket 当前 WebSocket 连接，归属身份已由握手层建立
     * @param message 协议未支持的二进制帧，仅用于拒绝和关闭当前连接
     */
    @Override protected void handleBinaryMessage(WebSocketSession socket, BinaryMessage message) {
        metrics.rejected("UNSUPPORTED_FRAME"); connections.terminate(socket.getId(), "UNSUPPORTED_FRAME");
    }
    /**
     * 将底层传输错误归一化并触发会话清理。
     *
     * @param socket 当前 WebSocket 连接，归属身份已由握手层建立
     * @param failure 底层传输或异步回调报告的失败，不直接公开其正文
     */
    @Override public void handleTransportError(WebSocketSession socket, Throwable failure) {
        metrics.rejected("TRANSPORT_FAILURE"); connections.terminate(socket.getId(), "TRANSPORT_FAILURE");
    }
    /**
     * 在远端断开回调中释放会话及租约，重复回调保持幂等。
     *
     * @param socket 当前 WebSocket 连接，归属身份已由握手层建立
     * @param status 远端关闭帧状态；本地清理统一按断开事件执行
     */
    @Override public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) { connections.terminate(socket.getId(), "DISCONNECTED"); }
    /**
     * 声明接收分片，由应用累计限制整条消息大小。
     *
     * @return 始终为 true，表示由应用累计分片并限制完整消息大小
     */
    @Override public boolean supportsPartialMessages() { return true; }
}
