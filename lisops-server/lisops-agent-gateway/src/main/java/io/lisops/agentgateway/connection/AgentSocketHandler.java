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

@Component
public final class AgentSocketHandler extends AbstractWebSocketHandler {
    public static final String AUTHENTICATION = AgentSocketHandler.class.getName() + ".authentication";
    private final AgentConnections connections;
    private final VersionRouter protocol;
    private final GatewayMetrics metrics;
    public AgentSocketHandler(AgentConnections connections, VersionRouter protocol, GatewayMetrics metrics) {
        this.connections = connections; this.protocol = protocol; this.metrics = metrics;
    }

    @Override public void afterConnectionEstablished(WebSocketSession socket) throws IOException {
        if (socket instanceof StandardWebSocketSession standard) {
            // Tomcat's synchronous sender otherwise blocks shutdown longer than the connection cleanup contract.
            standard.getNativeSession().getUserProperties().put("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT", 5000L);
        }
        try { connections.open(socket, (AuthenticatedConnection) socket.getAttributes().remove(AUTHENTICATION)); }
        catch (ApiException unavailable) { connections.terminate(socket.getId(), "DEPENDENCY_UNAVAILABLE"); }
        catch (IOException failed) { connections.terminate(socket.getId(), "TRANSPORT_FAILURE"); throw failed; }
    }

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

    @Override protected void handleBinaryMessage(WebSocketSession socket, BinaryMessage message) {
        metrics.rejected("UNSUPPORTED_FRAME"); connections.terminate(socket.getId(), "UNSUPPORTED_FRAME");
    }
    @Override public void handleTransportError(WebSocketSession socket, Throwable failure) {
        metrics.rejected("TRANSPORT_FAILURE"); connections.terminate(socket.getId(), "TRANSPORT_FAILURE");
    }
    @Override public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) { connections.terminate(socket.getId(), "DISCONNECTED"); }
    @Override public boolean supportsPartialMessages() { return true; }
}
