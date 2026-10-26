package io.lisops.controlplane.agents;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AgentInternalController {
    private final AgentCredentialService credentials;
    private final AgentEpochAllocator allocator;
    private final AgentPresenceService presence;
    public AgentInternalController(AgentCredentialService credentials,AgentEpochAllocator allocator,AgentPresenceService presence) {
        this.credentials=credentials; this.allocator=allocator; this.presence=presence;
    }
    @PostMapping("/internal/agent/v1/register")
    public AgentTypes.Identity register(@Valid @RequestBody AgentTypes.Registration request) { return credentials.register(request); }
    @PostMapping("/internal/agent/v1/authenticate")
    public AgentTypes.Authenticated authenticate(@Valid @RequestBody AgentTypes.Authentication request) { return credentials.authenticate(request); }
    @PostMapping("/internal/agent/v1/connections/allocate")
    public AgentTypes.Allocated allocate(@Valid @RequestBody AgentTypes.Allocation request) { return allocator.allocate(request); }
    @PostMapping("/internal/agent/v1/connections/heartbeat")
    public AgentTypes.Heartbeat heartbeat(@Valid @RequestBody AgentTypes.HeartbeatRequest request) { return presence.heartbeat(request); }
    @PostMapping("/internal/agent/v1/connections/close")
    public AgentTypes.Accepted close(@Valid @RequestBody AgentTypes.Close request) { return presence.close(request); }
    @PostMapping("/internal/agent/v1/connections/validate")
    public AgentTypes.Valid validate(@Valid @RequestBody AgentTypes.Validation request) {
        credentials.authenticate(new AgentTypes.Authentication(request.agentId(),request.credential()));
        return new AgentTypes.Valid(presence.validate(request));
    }
}
