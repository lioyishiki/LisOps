package io.lisops.controlplane.agents;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.security.SecurityRedis;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import org.springframework.stereotype.Component;

@Component
public class AgentRouteVerifier {
    private final SecurityRedis redis;
    private final ObjectMapper json;
    private final Clock clock;
    public AgentRouteVerifier(SecurityRedis redis,ObjectMapper json,Clock clock) { this.redis=redis; this.json=json; this.clock=clock; }

    public boolean current(AgentTypes.Connection connection) {
        String route=redis.get("agent-route:"+connection.agentId());
        if (route==null) return false;
        try { return matches(json.readTree(route),connection); }
        catch (JsonProcessingException | DateTimeParseException invalid) { return false; }
    }

    private boolean matches(JsonNode route,AgentTypes.Connection connection) {
        return route.isObject() && connection.agentId().toString().equals(route.path("agentId").asText())
                && connection.gatewayId().equals(route.path("gatewayId").asText())
                && connection.connectionId().equals(route.path("connectionId").asText())
                && Long.toString(connection.connectionEpoch()).equals(route.path("epoch").asText())
                && connection.recoveryGeneration().equals(route.path("recoveryGeneration").asText())
                && clock.instant().isBefore(Instant.parse(route.path("leaseExpiresAt").asText()));
    }
}
