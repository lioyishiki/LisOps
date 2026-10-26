package io.lisops.agentgateway.auth;

import io.lisops.agentgateway.connection.AgentRoute;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public final class AgentCredentialVerifier {
    private final AgentControlClient control;
    private final RuntimeProperties runtime;
    public AgentCredentialVerifier(AgentControlClient control, RuntimeProperties runtime) {
        this.control = control; this.runtime = runtime;
    }

    public AuthenticatedConnection authenticate(String agentId, String authorization) {
        if (agentId == null || !agentId.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}") || authorization == null
                || !authorization.matches("Bearer lisagent1\\.[A-Za-z0-9_-]{43}\\.[a-f0-9-]{36}\\.[A-Za-z0-9_-]{43}")) throw rejected();
        String credential = authorization.substring(7);
        var identity = control.authenticate(agentId, credential);
        String generation = identity.path("recoveryGeneration").asText("");
        if (!agentId.equals(identity.path("agentId").asText()) || !generation.matches("[A-Za-z0-9_-]{43}")) throw rejected();
        var proposed = new AgentRoute(agentId, runtime.instanceId(), UUID.randomUUID().toString(), "1",
                Instant.now().plusSeconds(30).toString(), generation);
        var allocation = control.allocate(proposed, credential, UUID.randomUUID().toString());
        var epochNode = allocation.path("connectionEpoch");
        if (!epochNode.isIntegralNumber() || !epochNode.canConvertToLong()) throw rejected();
        long epoch = epochNode.longValue();
        if (epoch < 1 || epoch > 9007199254740991L || !agentId.equals(allocation.path("agentId").asText())
                || !generation.equals(allocation.path("recoveryGeneration").asText())) throw rejected();
        var route = new AgentRoute(agentId, proposed.gatewayId(), proposed.connectionId(), Long.toString(epoch), proposed.leaseExpiresAt(), generation);
        return new AuthenticatedConnection(route, credential);
    }

    public record AuthenticatedConnection(AgentRoute route, String credential) {
        @Override public String toString() { return "AuthenticatedConnection[agentId=" + route.agentId() + ",credential=REDACTED]"; }
    }
    private static ApiException rejected() { return new ApiException("AGENT_AUTH_REJECTED", "探针身份验证失败", HttpStatus.UNAUTHORIZED); }
}
