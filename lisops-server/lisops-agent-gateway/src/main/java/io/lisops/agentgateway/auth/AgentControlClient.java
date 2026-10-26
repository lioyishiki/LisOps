package io.lisops.agentgateway.auth;

import com.alibaba.nacos.api.exception.NacosException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.agentgateway.connection.AgentRoute;
import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.http.BoundedHttpTransport;
import io.lisops.foundation.http.RequestContext;
import io.lisops.foundation.registry.ServiceRegistry;
import io.lisops.foundation.security.SecuritySecrets;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public final class AgentControlClient {
    private final ServiceRegistry registry;
    private final AgentServiceProperties properties;
    private final ObjectMapper json;
    private final BoundedHttpTransport transport = new BoundedHttpTransport(Duration.ofSeconds(3), Duration.ofSeconds(1), 65536);
    private final BoundedHttpTransport probeTransport = new BoundedHttpTransport(Duration.ofSeconds(8), Duration.ofSeconds(1), 65536);

    public AgentControlClient(ServiceRegistry registry, AgentServiceProperties properties, ObjectMapper json) {
        this.registry = registry; this.properties = properties; this.json = json; properties.validate();
    }

    public JsonNode registration(JsonNode registration) { return control("/register", registration); }
    public JsonNode authenticate(String agentId, String credential) {
        return control("/authenticate", Map.of("agentId", agentId, "credential", credential));
    }

    public JsonNode allocate(AgentRoute proposed, String credential, String requestId) {
        Map<String, Object> request = identity(proposed);
        request.put("requestId", requestId); request.put("credential", credential);
        request.remove("connectionEpoch");
        return control("/connections/allocate", request, requestId);
    }

    public JsonNode heartbeat(AgentRoute current, JsonNode payload, String messageId) {
        Map<String, Object> request = identity(current);
        payload.fields().forEachRemaining(field -> request.put(field.getKey(), field.getValue()));
        return control("/connections/heartbeat", request, messageId);
    }
    public void closed(AgentRoute current, String reason) {
        Map<String, Object> request = identity(current); request.put("reason", reason);
        control("/connections/close", request, current.connectionId());
    }
    public boolean valid(AgentRoute current, String credential) {
        Map<String, Object> request = identity(current); request.put("credential", credential);
        return control("/connections/validate", request).path("valid").asBoolean(false);
    }

    public JsonNode remoteProbe(AgentRoute owner, Object request) {
        try {
            var instance = registry.instances("agent-gateway").stream()
                    .filter(candidate -> owner.gatewayId().equals(candidate.getMetadata().get("instanceId")))
                    .findFirst().orElseThrow(AgentControlClient::unavailable);
            return post(properties.internalEndpoint(instance.getIp(), instance.getPort(), "/internal/agent/v1/probe/local"),
                    request, probeTransport, requestId());
        } catch (NacosException unavailable) { throw unavailable(); }
    }

    private JsonNode control(String suffix, Object request) {
        return control(suffix, request, requestId());
    }

    private JsonNode control(String suffix, Object request, String requestId) {
        try {
            var instances = registry.instances("control-plane");
            if (instances.isEmpty()) throw unavailable();
            var instance = instances.getFirst();
            return post(properties.internalEndpoint(instance.getIp(), instance.getPort(), "/internal/agent/v1" + suffix), request, transport, requestId);
        } catch (NacosException unavailable) { throw unavailable(); }
    }

    private JsonNode post(URI endpoint, Object request, BoundedHttpTransport client, String requestId) {
        try {
            var outgoing = new Request.Builder().url(endpoint.toString()).header("X-Lisops-Agent-Service-Token", properties.serviceToken())
                    .header("X-Request-Id", traceId(requestId)).post(RequestBody.create(json.writeValueAsBytes(request), MediaType.get("application/json")));
            RequestContext context = RequestContext.current();
            if (context != null) outgoing.header("traceparent", context.traceparent());
            var response = client.exchange(outgoing.build());
            if (response.statusCode() < 200 || response.statusCode() > 299) throw rejected(response.statusCode());
            JsonNode document = json.readTree(response.body());
            if (document == null || !document.isObject()) throw unavailable();
            return document;
        } catch (IOException unavailable) { throw unavailable(); }
    }

    private static String requestId() {
        RequestContext context = RequestContext.current();
        return context == null ? java.util.UUID.randomUUID().toString() : context.requestId();
    }

    private static String traceId(String requestId) {
        return requestId.matches("[a-zA-Z0-9._-]{1,64}") ? requestId : SecuritySecrets.sha256(requestId);
    }

    private static Map<String, Object> identity(AgentRoute current) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("agentId", current.agentId()); request.put("gatewayId", current.gatewayId());
        request.put("connectionId", current.connectionId()); request.put("connectionEpoch", Long.parseLong(current.epoch()));
        request.put("recoveryGeneration", current.recoveryGeneration());
        return request;
    }

    private static ApiException unavailable() { return new ApiException("AGENT_CONTROL_UNAVAILABLE", "探针控制服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE); }
    private static ApiException rejected(int status) {
        HttpStatus failure = switch (status) {
            case 400 -> HttpStatus.BAD_REQUEST;
            case 401, 403 -> HttpStatus.UNAUTHORIZED;
            case 409 -> HttpStatus.CONFLICT;
            case 410 -> HttpStatus.GONE;
            default -> HttpStatus.SERVICE_UNAVAILABLE;
        };
        return new ApiException("AGENT_REQUEST_REJECTED", "探针身份或请求已失效", failure);
    }
    @PreDestroy public void close() { transport.close(); probeTransport.close(); }
}
