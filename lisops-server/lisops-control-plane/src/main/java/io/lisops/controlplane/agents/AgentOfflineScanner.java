package io.lisops.controlplane.agents;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class AgentOfflineScanner {
    private final AgentPresenceService presence;
    public AgentOfflineScanner(AgentPresenceService presence) { this.presence=presence; }
    @Scheduled(fixedDelay=10000)
    public void scan() { presence.reconcile(); }
}
