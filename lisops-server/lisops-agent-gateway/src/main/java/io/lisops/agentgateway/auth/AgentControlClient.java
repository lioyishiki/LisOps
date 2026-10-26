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

/** 使用内部服务身份调用控制面和精确目标网关，统一传播追踪信息并限制请求资源。 */
@Component
public final class AgentControlClient {
    private final ServiceRegistry registry;
    private final AgentServiceProperties properties;
    private final ObjectMapper json;
    private final BoundedHttpTransport transport = new BoundedHttpTransport(Duration.ofSeconds(3), Duration.ofSeconds(1), 65536);
    private final BoundedHttpTransport probeTransport = new BoundedHttpTransport(Duration.ofSeconds(8), Duration.ofSeconds(1), 65536);

    /** 注入服务发现、专用服务身份与序列化器，并在创建时校验服务令牌。 */
    public AgentControlClient(ServiceRegistry registry, AgentServiceProperties properties, ObjectMapper json) {
        this.registry = registry; this.properties = properties; this.json = json; properties.validate();
    }

    /** 将严格解析后的注册请求交给控制面消费一次性凭据。 */
    public JsonNode registration(JsonNode registration) { return control("/register", registration); }
    /** 向控制面验证探针标识与长期凭据，取得当前恢复世代。 */
    public JsonNode authenticate(String agentId, String credential) {
        return control("/authenticate", Map.of("agentId", agentId, "credential", credential));
    }

    /** 携带幂等请求标识申请权威连接代次，不把占位代次作为申请结果。 */
    public JsonNode allocate(AgentRoute proposed, String credential, String requestId) {
        Map<String, Object> request = identity(proposed);
        request.put("requestId", requestId); request.put("credential", credential);
        request.remove("connectionEpoch");
        return control("/connections/allocate", request, requestId);
    }

    /** 提交当前连接的心跳载荷，并使用消息标识关联控制面审计。 */
    public JsonNode heartbeat(AgentRoute current, JsonNode payload, String messageId) {
        Map<String, Object> request = identity(current);
        payload.fields().forEachRemaining(field -> request.put(field.getKey(), field.getValue()));
        return control("/connections/heartbeat", request, messageId);
    }
    /** 通知控制面当前连接关闭，携带连接身份以隔离迟到关闭事件。 */
    public void closed(AgentRoute current, String reason) {
        Map<String, Object> request = identity(current); request.put("reason", reason);
        control("/connections/close", request, current.connectionId());
    }
    /** 复核当前连接及凭据是否仍被控制面认可，缺少有效确认视为失败。 */
    public boolean valid(AgentRoute current, String credential) {
        Map<String, Object> request = identity(current); request.put("credential", credential);
        return control("/connections/validate", request).path("valid").asBoolean(false);
    }

    /** 按路由的实例标识寻找精确归属网关，以独立探测超时转发请求。 */
    public JsonNode remoteProbe(AgentRoute owner, Object request) {
        try {
            var instance = registry.instances("agent-gateway").stream()
                    .filter(candidate -> owner.gatewayId().equals(candidate.getMetadata().get("instanceId")))
                    .findFirst().orElseThrow(AgentControlClient::unavailable);
            return post(properties.internalEndpoint(instance.getIp(), instance.getPort(), "/internal/agent/v1/probe/local"),
                    request, probeTransport, requestId());
        } catch (NacosException unavailable) { throw unavailable(); }
    }

    /** 发现控制面实例并发送内部调用，缺少健康实例或发现失败时拒绝服务。 */
    private JsonNode control(String suffix, Object request) {
        return control(suffix, request, requestId());
    }

    /** 发现控制面实例并发送内部调用，缺少健康实例或发现失败时拒绝服务。 */
    private JsonNode control(String suffix, Object request, String requestId) {
        try {
            var instances = registry.instances("control-plane");
            if (instances.isEmpty()) throw unavailable();
            var instance = instances.getFirst();
            return post(properties.internalEndpoint(instance.getIp(), instance.getPort(), "/internal/agent/v1" + suffix), request, transport, requestId);
        } catch (NacosException unavailable) { throw unavailable(); }
    }

    /** 携带专用服务令牌和追踪头发起有界 HTTP 调用，并验证状态码及 JSON 响应。 */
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

    /** 优先复用当前请求标识，后台调用则生成独立标识。 */
    private static String requestId() {
        RequestContext context = RequestContext.current();
        return context == null ? java.util.UUID.randomUUID().toString() : context.requestId();
    }

    /** 保留可安全传递的请求标识，其余标识映射为摘要以符合追踪头约束。 */
    private static String traceId(String requestId) {
        return requestId.matches("[a-zA-Z0-9._-]{1,64}") ? requestId : SecuritySecrets.sha256(requestId);
    }

    /** 从租约提取跨服务校验所需身份字段，不包含套接字或凭据。 */
    private static Map<String, Object> identity(AgentRoute current) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("agentId", current.agentId()); request.put("gatewayId", current.gatewayId());
        request.put("connectionId", current.connectionId()); request.put("connectionEpoch", Long.parseLong(current.epoch()));
        request.put("recoveryGeneration", current.recoveryGeneration());
        return request;
    }

    /** 生成统一控制服务不可用错误，屏蔽网络和服务发现细节。 */
    private static ApiException unavailable() { return new ApiException("AGENT_CONTROL_UNAVAILABLE", "探针控制服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE); }
    /** 将上游拒绝状态映射为稳定业务状态，不传播上游响应正文。 */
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
    /** 关闭普通调用与探测调用的独立 HTTP 资源。 */
    @PreDestroy public void close() { transport.close(); probeTransport.close(); }
}
