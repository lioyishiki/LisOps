package io.lisops.agentgateway.connection;

import java.time.Instant;

public record AgentRoute(String agentId, String gatewayId, String connectionId, String epoch,
                         String leaseExpiresAt, String recoveryGeneration) {
    public AgentRoute renewed(Instant receivedAt) {
        return new AgentRoute(agentId, gatewayId, connectionId, epoch, receivedAt.plusSeconds(30).toString(), recoveryGeneration);
    }
    public boolean live(Instant now) { return Instant.parse(leaseExpiresAt).isAfter(now); }
}
