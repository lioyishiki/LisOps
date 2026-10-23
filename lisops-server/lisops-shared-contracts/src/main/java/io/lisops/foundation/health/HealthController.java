package io.lisops.foundation.health;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.http.RequestContext;
import io.lisops.foundation.registry.ServiceRegistry;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {
    private final ReadinessState readiness;
    private final ServiceRegistry registry;
    public HealthController(ReadinessState readiness, ServiceRegistry registry) {
        this.readiness = readiness; this.registry = registry;
    }

    @GetMapping("/livez")
    public ApiResponse<?> live() { return ApiResponse.success(Map.of("status", "UP")); }

    @GetMapping("/readyz")
    public ResponseEntity<ApiResponse<?>> ready() {
        String status = readiness.status();
        if (!status.equals("DOWN")) return ResponseEntity.ok(ApiResponse.success(Map.of("status", status)));
        var context = RequestContext.current();
        ApiResponse<?> unavailable = new ApiResponse<>("DEPENDENCY_UNAVAILABLE", "依赖尚未就绪",
                Map.of("status", "DOWN"), context.requestId(), context.traceId());
        return ResponseEntity.status(503).body(unavailable);
    }

    @GetMapping("/internal/diagnostics")
    public ApiResponse<?> diagnostics() {
        return ApiResponse.success(Map.of("dependencies", readiness.diagnosticStates(), "registryCode", registry.failureCode()));
    }
}
