package io.lisops.agentgateway.protocol;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public final class CorrelationRegistry {
    private final ConcurrentHashMap<String, CompletableFuture<AgentEnvelope>> waiting = new ConcurrentHashMap<>();
    public synchronized CompletableFuture<AgentEnvelope> request(String messageId) {
        if (waiting.size() >= 128) throw new ProtocolFailure("REQUEST_CAPACITY");
        var response = new CompletableFuture<AgentEnvelope>();
        if (waiting.putIfAbsent(messageId, response) != null) throw new ProtocolFailure("MESSAGE_CONFLICT");
        response.orTimeout(5, TimeUnit.SECONDS).whenComplete((ignored, failure) -> waiting.remove(messageId, response));
        return response;
    }
    public void complete(AgentEnvelope envelope) {
        var response = envelope.correlationId() == null ? null : waiting.remove(envelope.correlationId());
        if (response == null) throw new ProtocolFailure("UNKNOWN_CORRELATION");
        response.complete(envelope);
    }
    public synchronized void close() {
        waiting.values().forEach(response -> response.completeExceptionally(new ProtocolFailure("CONNECTION_CLOSED")));
        waiting.clear();
    }
    public int size() { return waiting.size(); }
}
