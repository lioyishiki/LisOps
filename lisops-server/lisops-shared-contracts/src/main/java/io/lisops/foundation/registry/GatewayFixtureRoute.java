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

/** 仅供基础测试的诊断转发入口，用真实服务发现和有界传输验证路由。 */
@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "api-gateway")
public class GatewayFixtureRoute {
    private final ServiceRegistry registry;
    private final BoundedHttpTransport transport = new BoundedHttpTransport(Duration.ofSeconds(3), Duration.ofSeconds(1), 262144);

    /** 绑定控制面服务发现入口；此控制器仅在测试配置启用。 */
    public GatewayFixtureRoute(ServiceRegistry registry) { this.registry = registry; }

    /** 限制合成诊断请求大小，透传上游状态与 JSON 字节并映射网络失败。 */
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

    /** 发现控制面后构造夹具请求，并传播当前追踪及请求标识。 */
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

    /** 回收夹具转发使用的 HTTP 传输资源。 */
    @PreDestroy public void close() { transport.close(); }
}
