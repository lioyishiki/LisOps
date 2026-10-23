package io.lisops.foundation.health;

import io.lisops.foundation.config.RuntimeProperties;
import jakarta.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ReadinessState {
    private final Map<String, Callable<Boolean>> probes = new LinkedHashMap<>();
    private final Map<String, String> states = new ConcurrentHashMap<>();
    private final Set<String> probing = ConcurrentHashMap.newKeySet();
    private final Set<String> critical;
    private final ExecutorService executor = Executors.newFixedThreadPool(8, Thread.ofPlatform().daemon().factory());

    public ReadinessState(RuntimeProperties runtime, List<DependencyProbe> dependencies) {
        dependencies.forEach(dependency -> probes.put(dependency.name(), dependency.available()));
        critical = switch (runtime.role()) {
            case "control-plane" -> Set.of("registry", "redis", "database", "broker");
            case "task-worker" -> Set.of("registry", "database", "broker");
            default -> Set.of("registry", "redis");
        };
        probes.keySet().forEach(dependency -> states.put(dependency, "DOWN"));
    }

    @Scheduled(fixedDelay = 1000)
    public void refresh() {
        probes.forEach((dependency, probe) -> {
            if (probing.add(dependency)) executor.submit(() -> probe(dependency, probe));
        });
    }

    private void probe(String dependency, Callable<Boolean> probe) {
        try {
            states.put(dependency, probe.call() ? "UP" : "DOWN");
        } catch (Exception dependencyFailure) {
            // Dependency exceptions become an unavailable state, never a successful fallback or a public stack trace.
            states.put(dependency, "DOWN");
            if (dependencyFailure instanceof InterruptedException) Thread.currentThread().interrupt();
        } finally { probing.remove(dependency); }
    }

    public String status() {
        Map<String, String> snapshot = Map.copyOf(states);
        if (critical.stream().anyMatch(dependency -> !"UP".equals(snapshot.get(dependency)))) return "DOWN";
        return snapshot.containsValue("DOWN") ? "DEGRADED" : "UP";
    }
    public Map<String, String> diagnosticStates() { return Map.copyOf(states); }
    @PreDestroy public void close() { executor.shutdownNow(); }
}
