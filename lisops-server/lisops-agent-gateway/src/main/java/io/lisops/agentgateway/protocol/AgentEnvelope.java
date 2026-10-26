package io.lisops.agentgateway.protocol;

import com.fasterxml.jackson.databind.JsonNode;

public record AgentEnvelope(int protocolVersion, String messageId, String agentId, long connectionEpoch,
                            long sequence, String correlationId, String type, String sentAt, JsonNode payload) {}
