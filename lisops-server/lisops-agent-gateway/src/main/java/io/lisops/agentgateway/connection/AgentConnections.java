package io.lisops.agentgateway.connection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.agentgateway.auth.AgentControlClient;
import io.lisops.agentgateway.auth.AgentCredentialVerifier.AuthenticatedConnection;
import io.lisops.agentgateway.protocol.AgentEnvelope;
import io.lisops.agentgateway.protocol.ProtocolFailure;
import io.lisops.foundation.http.ApiException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

@Component
public final class AgentConnections {
    private final ConcurrentHashMap<String, AgentSession> sessions = new ConcurrentHashMap<>();
    private final AgentControlClient control;
    private final RouteLeaseRepository routes;
    private final ObjectMapper json;
    private final GatewayMetrics metrics;
    private final ExecutorService validations = Executors.newVirtualThreadPerTaskExecutor();

    public AgentConnections(AgentControlClient control, RouteLeaseRepository routes, ObjectMapper json, GatewayMetrics metrics) {
        this.control = control; this.routes = routes; this.json = json; this.metrics = metrics;
        metrics.connections(sessions, Map::size);
    }

    public void open(WebSocketSession socket, AuthenticatedConnection authentication) throws IOException {
        var connection = new AgentSession(socket, authentication.route(), authentication.credential(), json);
        sessions.put(socket.getId(), connection);
        if (!control.valid(connection.route(), connection.credential())) { terminate(socket.getId(), "STALE_EPOCH"); return; }
        if (!routes.register(connection.route())) { terminate(socket.getId(), "STALE_EPOCH"); return; }
        if (!control.valid(connection.route(), connection.credential())) { terminate(socket.getId(), "STALE_EPOCH"); return; }
        connection.send("CONNECTION_READY", null, json.valueToTree(Map.of("heartbeatSeconds", 10,
                "recoveryGeneration", connection.route().recoveryGeneration())));
        metrics.connected();
        sessions.forEach((socketId, previous) -> {
            if (!socketId.equals(socket.getId()) && previous.route().agentId().equals(connection.route().agentId())
                    && Long.parseLong(previous.route().epoch()) < Long.parseLong(connection.route().epoch()))
                terminate(socketId, "CONNECTION_REPLACED");
        });
    }

    public AgentSession session(String socketId) {
        AgentSession connection = sessions.get(socketId);
        if (connection == null || !connection.active()) throw new ProtocolFailure("CONNECTION_CLOSED");
        return connection;
    }

    public void receive(String socketId, AgentEnvelope envelope, String serialized) throws IOException {
        AgentSession connection = session(socketId);
        if (!routes.isCurrent(connection.route())) throw new ProtocolFailure("STALE_EPOCH");
        connection.accept(envelope, serialized);
        switch (envelope.type()) {
            case "HEARTBEAT" -> heartbeat(connection, envelope);
            case "PROBE_RESPONSE" -> connection.correlations().complete(envelope);
            default -> throw new ProtocolFailure("UNSUPPORTED_TYPE");
        }
    }

    private void heartbeat(AgentSession connection, AgentEnvelope envelope) throws IOException {
        AgentRoute renewed = connection.route().renewed(Instant.now());
        if (!routes.renew(renewed)) throw new ProtocolFailure("STALE_EPOCH");
        JsonNode receipt = control.heartbeat(renewed, envelope.payload(), envelope.messageId());
        if (!receipt.path("accepted").asBoolean(false)) throw new ProtocolFailure("STALE_EPOCH");
        String receivedAt = receipt.path("lastValidHeartbeatAt").asText("");
        try { Instant.parse(receivedAt); }
        catch (java.time.format.DateTimeParseException invalid) { throw new ProtocolFailure("CONTROL_UNAVAILABLE"); }
        connection.send("HEARTBEAT_ACK", envelope.messageId(), json.valueToTree(Map.of("receivedAt", receivedAt)));
        metrics.heartbeat();
    }

    public JsonNode probe(AgentRoute expected, String nonce) {
        AgentSession connection = sessions.values().stream().filter(candidate -> sameConnection(candidate.route(), expected))
                .findFirst().orElseThrow(AgentConnections::offline);
        if (!routes.isCurrent(expected) || !control.valid(expected, connection.credential())) throw offline();
        String messageId = UUID.randomUUID().toString();
        var response = connection.correlations().request(messageId);
        try {
            connection.sendIdentified(new AgentSession.Outgoing(messageId, "PROBE_REQUEST", null, json.valueToTree(Map.of("nonce", nonce))));
            AgentEnvelope envelope = response.get();
            if (!routes.isCurrent(expected) || !control.valid(expected, connection.credential())
                    || !nonce.equals(envelope.payload().path("nonce").asText())) throw offline();
            return probeResponse(envelope, Instant.now());
        } catch (IOException | ExecutionException failed) { response.cancel(false); throw offline(); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); response.cancel(false); throw offline(); }
    }

    private JsonNode probeResponse(AgentEnvelope envelope, Instant receivedAt) {
        var response = json.createObjectNode();
        response.put("agentId", envelope.agentId()); response.put("connectionEpoch", envelope.connectionEpoch());
        response.put("correlationId", envelope.correlationId()); response.put("receivedAt", receivedAt.toString());
        envelope.payload().fields().forEachRemaining(field -> response.set(field.getKey(), field.getValue()));
        return response;
    }

    public void terminate(String socketId, String reason) {
        AgentSession connection = sessions.remove(socketId);
        if (connection == null) return;
        try { connection.close(reason); }
        catch (IOException failed) { metrics.rejected("CLOSE_IO_FAILURE"); }
        try { routes.release(connection.route()); }
        catch (ApiException unavailable) { metrics.rejected("ROUTE_CLEANUP_UNAVAILABLE"); }
        try { control.closed(connection.route(), reason); }
        catch (ApiException unavailable) { metrics.rejected("CONTROL_CLEANUP_UNAVAILABLE"); }
    }

    @Scheduled(fixedDelay = 5000)
    public void validateConnections() {
        sessions.forEach((socketId, connection) -> {
            if (connection.beginValidation()) validations.execute(() -> validate(socketId, connection));
        });
    }

    private void validate(String socketId, AgentSession connection) {
        try {
            if (!routes.isCurrent(connection.route()) || !control.valid(connection.route(), connection.credential()))
                terminate(socketId, "IDENTITY_INVALID");
        } catch (ApiException unavailable) { terminate(socketId, "DEPENDENCY_UNAVAILABLE"); }
        finally { connection.endValidation(); }
    }

    private static boolean sameConnection(AgentRoute first, AgentRoute second) {
        return first.agentId().equals(second.agentId()) && first.connectionId().equals(second.connectionId())
                && first.epoch().equals(second.epoch()) && first.recoveryGeneration().equals(second.recoveryGeneration());
    }
    private static ApiException offline() { return new ApiException("AGENT_OFFLINE", "探针当前离线或连接正在恢复", HttpStatus.CONFLICT); }
    @PreDestroy public void close() {
        sessions.keySet().forEach(socketId -> validations.execute(() -> terminate(socketId, "GATEWAY_SHUTDOWN")));
        validations.shutdown();
        try { if (!validations.awaitTermination(9, TimeUnit.SECONDS)) validations.shutdownNow(); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); validations.shutdownNow(); }
    }
}
