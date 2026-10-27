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
    private final BoundedHttpTransport metricsTransport = new BoundedHttpTransport(Duration.ofSeconds(12), Duration.ofSeconds(1), 262144);
    private final BoundedHttpTransport evidenceTransport = new BoundedHttpTransport(Duration.ofSeconds(11), Duration.ofSeconds(1), 270336);

    /**
     * 注入服务发现、专用服务身份与序列化器，并在创建时校验服务令牌。
     *
     * @param registry 按当前环境注册及发现健康服务实例的组件
     * @param properties 探针内部专用服务身份及回环传输配置
     * @param json 项目使用的 JSON 编码器；严格边界按需复制配置
     */
    public AgentControlClient(ServiceRegistry registry, AgentServiceProperties properties, ObjectMapper json) {
        this.registry = registry; this.properties = properties; this.json = json; properties.validate();
    }

    /**
     * 将严格解析后的注册请求交给控制面消费一次性凭据。
     *
     * @param registration 已严格解析且字段集合固定的探针注册 JSON
     * @return 控制面返回的注册身份 JSON，仅在本次注册响应中包含长期凭据
     */
    public JsonNode registration(JsonNode registration) { return control("/register", registration); }
    /**
     * 向控制面验证探针标识与长期凭据，取得当前恢复世代。
     *
     * @param agentId 当前探针的协议标识
     * @param credential 仅供服务端身份复核的探针长期凭据，禁止记录或公开
     * @return 控制面确认的探针身份及当前恢复世代 JSON
     */
    public JsonNode authenticate(String agentId, String credential) {
        return control("/authenticate", Map.of("agentId", agentId, "credential", credential));
    }

    /**
     * 携带幂等请求标识申请权威连接代次，不把占位代次作为申请结果。
     *
     * @param proposed 带独立连接标识及恢复世代的候选路由；代次由控制面另行分配
     * @param credential 仅供服务端身份复核的探针长期凭据，禁止记录或公开
     * @param requestId 跨服务传播的请求标识；非法追踪字符会映射为摘要
     * @return 控制面分配的连接代次和恢复身份 JSON
     */
    public JsonNode allocate(AgentRoute proposed, String credential, String requestId) {
        Map<String, Object> request = identity(proposed);
        request.put("requestId", requestId); request.put("credential", credential);
        request.remove("connectionEpoch");
        return control("/connections/allocate", request, requestId);
    }

    /**
     * 提交当前连接的心跳载荷，并使用消息标识关联控制面审计。
     *
     * @param current 需要精确匹配网关、连接、代次和恢复世代的路由身份
     * @param payload 已经由协议解析器校验的心跳基础信息和能力声明
     * @param messageId 当前协议消息或待响应请求的唯一标识
     * @return 控制面心跳接收结果，包含 accepted 及平台接收时间
     */
    public JsonNode heartbeat(AgentRoute current, JsonNode payload, String messageId) {
        Map<String, Object> request = identity(current);
        payload.fields().forEachRemaining(field -> request.put(field.getKey(), field.getValue()));
        return control("/connections/heartbeat", request, messageId);
    }
    /**
     * 通知控制面当前连接关闭，携带连接身份以隔离迟到关闭事件。
     *
     * @param current 需要精确匹配网关、连接、代次和恢复世代的路由身份
     * @param reason 固定且可安全用于指标或关闭帧的原因码
     */
    public void closed(AgentRoute current, String reason) {
        Map<String, Object> request = identity(current); request.put("reason", reason);
        control("/connections/close", request, current.connectionId());
    }
    /**
     * 复核当前连接及凭据是否仍被控制面认可，缺少有效确认视为失败。
     *
     * @param current 需要精确匹配网关、连接、代次和恢复世代的路由身份
     * @param credential 仅供服务端身份复核的探针长期凭据，禁止记录或公开
     * @return 控制面明确确认当前连接及凭据有效时为 true，否则为 false
     */
    public boolean valid(AgentRoute current, String credential) {
        Map<String, Object> request = identity(current); request.put("credential", credential);
        return control("/connections/validate", request).path("valid").asBoolean(false);
    }

    /**
     * 以最新认证身份补充主机及凭据版本，再发送指标批次或丢弃摘要。
     * @param current 当前连接租约
     * @param credential 只在内存保存的长期凭据
     * @param payload 已严格校验的批次或摘要
     * @param messageId 关联本次探针请求的标识
     * @return 控制面提交后的逐点回执或摘要接收结果
     */
    public JsonNode metricBatch(AgentRoute current, String credential, JsonNode payload, String messageId) {
        Map<String,Object> request = metricIdentity(current, credential);
        request.put("samples", payload.get("samples"));
        return control("/metrics/batches", request, messageId, metricsTransport);
    }

    /**
     * 提交精确丢弃线索；结果只证明摘要接收，不确认任何指标数值。
     * @param current 当前连接租约
     * @param credential 内存凭据
     * @param payload 丢弃摘要
     * @param messageId 请求关联标识
     * @return 摘要接收结果
     */
    public JsonNode metricDiscard(AgentRoute current, String credential, JsonNode payload, String messageId) {
        Map<String,Object> request = metricIdentity(current, credential);
        request.put("summary", payload);
        return control("/metrics/discards", request, messageId, metricsTransport);
    }

    /**
     * 从最新认证结果补充可信绑定，不接受探针自行声明主机及凭据版本。
     * @param current 当前路由
     * @param credential 当前内存凭据
     * @return 仅含可信连接身份的可扩展请求映射
     */
    private Map<String,Object> metricIdentity(AgentRoute current, String credential) {
        JsonNode authenticated = authenticate(current.agentId(), credential);
        if (!current.agentId().equals(authenticated.path("agentId").asText())
                || !current.recoveryGeneration().equals(authenticated.path("recoveryGeneration").asText())) throw unavailable();
        Map<String,Object> request = identity(current);
        request.put("hostId", authenticated.path("hostId").asText());
        request.put("credentialVersion", authenticated.path("credentialVersion").asLong());
        return request;
    }

    /**
     * 将诊断请求路由到持有精确连接的网关，保留原始授权和期限。
     * @param owner 当前共享路由
     * @param request 携带连接栅栏的内部转发对象
     * @return 目标网关验证后的诊断响应
     * @throws ApiException 服务发现或有界请求失败
     */
    public JsonNode remoteEvidence(AgentRoute owner, Object request) {
        try {
            var instance = registry.instances("agent-gateway").stream()
                    .filter(candidate -> owner.gatewayId().equals(candidate.getMetadata().get("instanceId")))
                    .findFirst().orElseThrow(AgentControlClient::unavailable);
            return post(properties.internalEndpoint(instance.getIp(), instance.getPort(), "/internal/agent/v1/evidence/local"),
                    request, evidenceTransport, requestId());
        } catch (NacosException failed) { throw unavailable(); }
    }

    /**
     * 按路由的实例标识寻找精确归属网关，以独立探测超时转发请求。
     *
     * @param owner 共享路由确认的精确连接归属网关及身份
     * @param request 携带探针、nonce 及完整连接栅栏的内部转发请求
     * @return 目标归属网关返回的当前连接探测结果 JSON
     * @throws ApiException 找不到精确归属网关，或发现、转发、响应校验失败
     */
    public JsonNode remoteProbe(AgentRoute owner, Object request) {
        try {
            var instance = registry.instances("agent-gateway").stream()
                    .filter(candidate -> owner.gatewayId().equals(candidate.getMetadata().get("instanceId")))
                    .findFirst().orElseThrow(AgentControlClient::unavailable);
            return post(properties.internalEndpoint(instance.getIp(), instance.getPort(), "/internal/agent/v1/probe/local"),
                    request, probeTransport, requestId());
        } catch (NacosException unavailable) { throw unavailable(); }
    }

    /**
     * 发现控制面实例并发送内部调用，缺少健康实例或发现失败时拒绝服务。
     *
     * @param suffix 控制面探针内部 API 的受控相对路径后缀
     * @param request 待序列化并发送的内部业务请求对象
     * @return 健康控制面返回的内部接口 JSON 对象，不为 null
     * @throws ApiException 未发现健康控制面，或内部调用及响应校验失败
     */
    private JsonNode control(String suffix, Object request) {
        return control(suffix, request, requestId());
    }

    /**
     * 发现控制面实例并发送内部调用，缺少健康实例或发现失败时拒绝服务。
     *
     * @param suffix 控制面探针内部 API 的受控相对路径后缀
     * @param request 待序列化并发送的内部业务请求对象
     * @param requestId 跨服务传播的请求标识；非法追踪字符会映射为摘要
     * @return 健康控制面返回的内部接口 JSON 对象，不为 null
     * @throws ApiException 未发现健康控制面，或内部调用及响应校验失败
     */
    private JsonNode control(String suffix, Object request, String requestId) {
        return control(suffix, request, requestId, transport);
    }

    /**
     * 为不同业务选择独立的总调用期限和响应预算，仍使用同一内部服务身份。
     * @param suffix 固定内部路径后缀
     * @param request 请求对象
     * @param requestId 安全传播的关联标识
     * @param client 本业务专用的有界传输器
     * @return 控制面返回的 JSON 对象
     * @throws ApiException 发现或调用失败
     */
    private JsonNode control(String suffix, Object request, String requestId, BoundedHttpTransport client) {
        try {
            var instances = registry.instances("control-plane");
            if (instances.isEmpty()) throw unavailable();
            var instance = instances.getFirst();
            return post(properties.internalEndpoint(instance.getIp(), instance.getPort(), "/internal/agent/v1" + suffix), request, client, requestId);
        } catch (NacosException unavailable) { throw unavailable(); }
    }

    /**
     * 携带专用服务令牌和追踪头发起有界 HTTP 调用，并验证状态码及 JSON 响应。
     *
     * @param endpoint 不携带凭据的目标 HTTP(S) 依赖地址
     * @param request 待序列化并发送的内部业务请求对象
     * @param client 禁止重试与重定向并限制响应体大小的 HTTP 传输器
     * @param requestId 跨服务传播的请求标识；非法追踪字符会映射为摘要
     * @return 状态成功且可解析为对象的响应 JSON，不为 null
     * @throws ApiException 上游拒绝请求、返回非对象 JSON 或发生传输及解析失败
     */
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

    /**
     * 优先复用当前请求标识，后台调用则生成独立标识。
     *
     * @return 当前上下文请求标识；请求外调用返回新生成的 UUID 标识
     */
    private static String requestId() {
        RequestContext context = RequestContext.current();
        return context == null ? java.util.UUID.randomUUID().toString() : context.requestId();
    }

    /**
     * 保留可安全传递的请求标识，其余标识映射为摘要以符合追踪头约束。
     *
     * @param requestId 跨服务传播的请求标识；非法追踪字符会映射为摘要
     * @return 符合追踪头字符约束的原标识或其 SHA-256 摘要
     */
    private static String traceId(String requestId) {
        return requestId.matches("[a-zA-Z0-9._-]{1,64}") ? requestId : SecuritySecrets.sha256(requestId);
    }

    /**
     * 从租约提取跨服务校验所需身份字段，不包含套接字或凭据。
     *
     * @param current 应提取完整身份栅栏的当前连接路由
     * @return 包含探针、网关、连接、整数代次及恢复世代的可扩充身份映射
     */
    private static Map<String, Object> identity(AgentRoute current) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("agentId", current.agentId()); request.put("gatewayId", current.gatewayId());
        request.put("connectionId", current.connectionId()); request.put("connectionEpoch", Long.parseLong(current.epoch()));
        request.put("recoveryGeneration", current.recoveryGeneration());
        return request;
    }

    /**
     * 生成统一控制服务不可用错误，屏蔽网络和服务发现细节。
     *
     * @return 固定 AGENT_CONTROL_UNAVAILABLE 业务异常，尚未抛出
     */
    private static ApiException unavailable() { return new ApiException("AGENT_CONTROL_UNAVAILABLE", "探针控制服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE); }
    /**
     * 将上游拒绝状态映射为稳定业务状态，不传播上游响应正文。
     *
     * @param status 控制面或目标网关返回的 HTTP 错误状态码
     * @return 映射上游状态后的安全 AGENT_REQUEST_REJECTED 异常，尚未抛出
     */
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
    @PreDestroy public void close() { transport.close(); probeTransport.close(); metricsTransport.close(); evidenceTransport.close(); }
}
