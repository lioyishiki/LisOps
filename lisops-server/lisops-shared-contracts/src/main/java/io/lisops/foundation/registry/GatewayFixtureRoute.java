package io.lisops.foundation.registry;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.http.BoundedHttpTransport;
import io.lisops.foundation.http.RequestContext;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import okhttp3.Request;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "api-gateway")
public class GatewayFixtureRoute {
    private final ServiceRegistry registry;
    private final BoundedHttpTransport transport = new BoundedHttpTransport(Duration.ofSeconds(3), Duration.ofSeconds(1), 262144);

    public GatewayFixtureRoute(ServiceRegistry registry) { this.registry = registry; }

    @PostMapping("/foundation/ai/diagnose")
    public ResponseEntity<byte[]> diagnose(@RequestBody byte[] content) throws Exception {
        if (content.length > 65536) throw new ApiException("INVALID_ARGUMENT", "请求超过大小限制", HttpStatus.BAD_REQUEST);
        var request = diagnosticRequest(content);
        try {
            var response = transport.exchange(request);
            return ResponseEntity.status(response.statusCode()).contentType(MediaType.APPLICATION_JSON).body(response.body());
        } catch (IOException unavailable) {
            throw new ApiException("ROUTE_UNAVAILABLE", "服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    private Request diagnosticRequest(byte[] content) throws Exception {
        var available = registry.instances("control-plane");
        if (available.isEmpty()) throw new ApiException("ROUTE_UNAVAILABLE", "服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE);
        var target = available.getFirst();
        URI endpoint = new URI("http", null, target.getIp(), target.getPort(), "/foundation/ai/diagnose", null, null);
        var context = RequestContext.current();
        return new Request.Builder().url(endpoint.toString())
                .header("Content-Type", "application/json").header("traceparent", context.traceparent())
                .header("X-Request-Id", context.requestId())
                .post(okhttp3.RequestBody.create(content, okhttp3.MediaType.get("application/json"))).build();
    }

    @PreDestroy public void close() { transport.close(); }
}
