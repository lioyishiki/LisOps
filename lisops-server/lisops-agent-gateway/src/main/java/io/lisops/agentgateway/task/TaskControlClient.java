package io.lisops.agentgateway.task;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.agentgateway.auth.AgentControlClient;
import io.lisops.agentgateway.connection.AgentRoute;
import io.lisops.agentgateway.protocol.AgentEnvelope;
import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.registry.ServiceRegistry;
import io.lisops.foundation.remote.TaskRemoteApis;
import feign.FeignException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 补充可信连接身份后提交任务事实，并复用官方发现和 Feign 精确转发。 */
@Component
public final class TaskControlClient {
    private final TaskRemoteApis.Control control;
    private final TaskRemoteApis.Owner owner;
    private final AgentControlClient identity;
    private final ServiceRegistry registry;
    private final AgentServiceProperties properties;

    /** 注入已装配传输边界的任务客户端与既有身份组件。 @param control 控制面客户端 @param owner 精确归属客户端 @param identity 认证客户端 @param registry 官方服务发现适配 @param properties 内部传输策略 */
    public TaskControlClient(TaskRemoteApis.Control control, TaskRemoteApis.Owner owner, AgentControlClient identity,
                             ServiceRegistry registry, AgentServiceProperties properties) {
        this.control = control; this.owner = owner; this.identity = identity;
        this.registry = registry; this.properties = properties;
    }

    /** 从最新认证结果构造可信报告，不接受探针自报主机与凭据版本。 @param route 当前连接身份 @param credential 内存凭据 @param message 已严格验证的上报 @return 持久接收结果 */
    public JsonNode report(AgentRoute route, String credential, AgentEnvelope message) {
        JsonNode authenticated = identity.authenticate(route.agentId(), credential);
        if (!route.agentId().equals(authenticated.path("agentId").asText())
                || !route.recoveryGeneration().equals(authenticated.path("recoveryGeneration").asText())
                || !identity.valid(route, credential)) throw unavailable();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("agentId", route.agentId()); report.put("hostId", authenticated.path("hostId").asText());
        report.put("credentialVersion", authenticated.path("credentialVersion").asLong());
        report.put("connectionEpoch", Long.parseLong(route.epoch())); report.put("recoveryGeneration", route.recoveryGeneration());
        report.put("connectionId", route.connectionId()); report.put("gatewayId", route.gatewayId());
        report.put("type", message.type()); report.put("payload", message.payload());
        try { return control.report(report); }
        catch (FeignException failed) { throw unavailable(); }
    }

    /** 只向已在发现中心确认的精确网关转发原始栅栏。 @param route 可信共享路由 @param forwarded 完整转发对象 @return 连接写入回执 */
    public JsonNode forward(AgentRoute route, Object forwarded) {
        try {
            var instance = registry.instances("agent-gateway").stream()
                    .filter(candidate -> route.gatewayId().equals(candidate.getMetadata().get("instanceId")))
                    .findFirst().orElseThrow(TaskControlClient::unavailable);
            return owner.dispatch(properties.internalEndpoint(instance.getHost(), instance.getPort(), ""), forwarded);
        } catch (FeignException | IllegalStateException failed) { throw unavailable(); }
    }

    /** 统一隐藏远端地址、凭据与正文。 @return 可重试的内部服务不可用异常 */
    private static ApiException unavailable() { return new ApiException("TASK_TRANSFER_UNAVAILABLE", "任务传输暂不可用", HttpStatus.SERVICE_UNAVAILABLE); }
}
