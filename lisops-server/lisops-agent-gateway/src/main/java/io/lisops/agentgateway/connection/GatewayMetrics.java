package io.lisops.agentgateway.connection;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.function.ToDoubleFunction;
import org.springframework.stereotype.Component;

@Component
public final class GatewayMetrics {
    private final MeterRegistry registry;
    public GatewayMetrics(MeterRegistry registry) { this.registry = registry; }
    public void rejected(String reason) { registry.counter("lisops.agent.rejections", "reason", reason).increment(); }
    public void heartbeat() { registry.counter("lisops.agent.heartbeats").increment(); }
    public void connected() { registry.counter("lisops.agent.connections.opened").increment(); }
    public <T> void connections(T connections, ToDoubleFunction<T> measurement) {
        registry.gauge("lisops.agent.connections.active", connections, measurement);
    }
}
