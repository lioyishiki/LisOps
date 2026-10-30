package io.lisops.agentgateway.auth;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.agentgateway.connection.AgentRoute;
import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.registry.ServiceRegistry;
import io.lisops.foundation.remote.AgentRemoteApis;
import feign.FeignException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 使用内部服务身份调用控制面和精确目标网关，统一传播追踪信息并限制请求资源。 */
@Component
public final class AgentControlClient {
    private final ServiceRegistry registry;
    private final AgentServiceProperties properties;
    private final AgentRemoteApis.Control control;
    private final AgentRemoteApis.Metrics metrics;
    private final AgentRemoteApis.OwnerProbe probes;
    private final AgentRemoteApis.OwnerEvidence evidence;

    /**
     * 注入服务发现、专用服务身份与序列化器，并在创建时校验服务令牌。
     *
     * @param registry 按当前环境注册及发现健康服务实例的组件
     * @param properties 探针内部专用服务身份及回环传输配置
     * @param control 控制面身份与连接接口
     * @param metrics 指标提交接口
     * @param probes 精确归属探测接口
     * @param evidence 精确归属证据接口
     */
    public AgentControlClient(ServiceRegistry registry, AgentServiceProperties properties,
                              AgentRemoteApis.Control control, AgentRemoteApis.Metrics metrics,
                              AgentRemoteApis.OwnerProbe probes, AgentRemoteApis.OwnerEvidence evidence) {
        this.registry = registry;
        this.properties = properties;
        this.control = control;
        this.metrics = metrics;
        this.probes = probes;
        this.evidence = evidence;
        properties.validate();
    }

    /**
     * 将严格解析后的注册请求交给控制面消费一次性凭据。
     *
     * @param registration 已严格解析且字段集合固定的探针注册 JSON
     * @return 控制面返回的注册身份 JSON，仅在本次注册响应中包含长期凭据
     */
    public JsonNode registration(JsonNode registration) { return invoke(() -> control.register(registration)); }
    /**
     * 向控制面验证探针标识与长期凭据，取得当前恢复世代。
     *
     * @param agentId 当前探针的协议标识
     * @param credential 仅供服务端身份复核的探针长期凭据，禁止记录或公开
     * @return 控制面确认的探针身份及当前恢复世代 JSON
     */
    public JsonNode authenticate(String agentId, String credential) {
        return invoke(() -> control.authenticate(Map.of("agentId", agentId, "credential", credential)));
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
        return invoke(() -> control.allocate(request, requestId));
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
        return invoke(() -> control.heartbeat(request, messageId));
    }
    /**
     * 通知控制面当前连接关闭，携带连接身份以隔离迟到关闭事件。
     *
     * @param current 需要精确匹配网关、连接、代次和恢复世代的路由身份
     * @param reason 固定且可安全用于指标或关闭帧的原因码
     */
    public void closed(AgentRoute current, String reason) {
        Map<String, Object> request = identity(current); request.put("reason", reason);
        invoke(() -> control.close(request, current.connectionId()));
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
        return invoke(() -> control.validate(request)).path("valid").asBoolean(false);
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
        return invoke(() -> metrics.batches(request, messageId));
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
        return invoke(() -> metrics.discards(request, messageId));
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
        ServiceInstance instance = ownerInstance(owner);
        return invoke(() -> evidence.collect(properties.internalEndpoint(instance.getHost(), instance.getPort(), ""), request));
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
        ServiceInstance instance = ownerInstance(owner);
        return invoke(() -> probes.probe(properties.internalEndpoint(instance.getHost(), instance.getPort(), ""), request));
    }

    /**
     * 按实例元数据查找精确连接归属，发现故障和实例缺失继续映射为统一不可用错误。
     *
     * @param owner 共享路由确认的连接归属，不允许改投其它健康网关
     * @return 与路由网关标识精确匹配的 Spring 服务实例
     * @throws ApiException 服务发现失败或精确归属实例不在发现结果中
     */
    private ServiceInstance ownerInstance(AgentRoute owner) {
        List<ServiceInstance> instances;
        try {
            instances = registry.instances("agent-gateway");
        } catch (IllegalStateException unavailable) { throw unavailable(); }
        return instances.stream().filter(candidate -> owner.gatewayId().equals(candidate.getMetadata().get("instanceId")))
                .findFirst().orElseThrow(AgentControlClient::unavailable);
    }

    /**
     * 将 Feign 传输或解码失败映射为稳定错误；上游业务拒绝继续保留原状态。
     *
     * @param call 已装配鉴权与有界传输的声明式远程调用
     * @return 远端返回且已完成 JSON 解码的响应
     */
    private JsonNode invoke(java.util.function.Supplier<JsonNode> call) {
        try { return call.get(); }
        catch (FeignException unavailable) { throw unavailable(); }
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
}
