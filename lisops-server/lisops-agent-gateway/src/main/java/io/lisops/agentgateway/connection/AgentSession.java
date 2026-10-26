package io.lisops.agentgateway.connection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.agentgateway.protocol.AgentEnvelope;
import io.lisops.agentgateway.protocol.CorrelationRegistry;
import io.lisops.agentgateway.protocol.FrameSizeGuard;
import io.lisops.agentgateway.protocol.MessageDeduplicator;
import io.lisops.agentgateway.protocol.ProtocolFailure;
import io.lisops.agentgateway.protocol.SequenceWindow;
import io.lisops.agentgateway.protocol.VersionRouter;
import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

public final class AgentSession {
    private final WebSocketSession socket;
    private final AgentRoute route;
    private final String credential;
    private final ObjectMapper json;
    private final SequenceWindow incoming = new SequenceWindow();
    private final MessageDeduplicator deduplication = new MessageDeduplicator();
    private final FrameSizeGuard fragments = new FrameSizeGuard();
    private final CorrelationRegistry correlations = new CorrelationRegistry();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean validating = new AtomicBoolean();
    private long outgoingSequence;

    public AgentSession(WebSocketSession socket, AgentRoute route, String credential, ObjectMapper json) {
        this.socket = socket; this.route = route; this.credential = credential; this.json = json;
    }
    public AgentRoute route() { return route; }
    public String credential() { return credential; }
    public CorrelationRegistry correlations() { return correlations; }
    public boolean beginValidation() { return !closed.get() && validating.compareAndSet(false, true); }
    public void endValidation() { validating.set(false); }
    public boolean active() { return !closed.get() && socket.isOpen(); }
    public synchronized String frame(TextMessage frame) { return fragments.append(frame.getPayload(), frame.isLast()); }

    public synchronized void accept(AgentEnvelope envelope, String serialized) {
        if (!route.agentId().equals(envelope.agentId()) || !route.epoch().equals(Long.toString(envelope.connectionEpoch())))
            throw new ProtocolFailure("STALE_EPOCH");
        deduplication.accept(envelope.messageId(), serialized);
        incoming.accept(envelope.sequence());
    }

    public synchronized String send(String type, String correlationId, JsonNode payload) throws IOException {
        return sendIdentified(new Outgoing(UUID.randomUUID().toString(), type, correlationId, payload));
    }
    public synchronized String sendIdentified(Outgoing message) throws IOException {
        if (!active() || outgoingSequence == VersionRouter.MAX_INTEGER) throw new ProtocolFailure("CONNECTION_CLOSED");
        var envelope = new AgentEnvelope(1, message.messageId(), route.agentId(), Long.parseLong(route.epoch()),
                ++outgoingSequence, message.correlationId(), message.type(), Instant.now().toString(), message.payload());
        socket.sendMessage(new TextMessage(json.writeValueAsBytes(envelope)));
        return message.messageId();
    }

    public void close(String reason) throws IOException {
        if (!closed.compareAndSet(false, true)) return;
        correlations.close();
        synchronized (this) { fragments.clear(); }
        if (socket.isOpen()) socket.close(new CloseStatus("FRAME_TOO_LARGE".equals(reason) ? 1009 : 1008, reason));
    }
    public record Outgoing(String messageId, String type, String correlationId, JsonNode payload) {}
}
