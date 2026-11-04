package io.lisops.agentgateway.task;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.agentgateway.connection.AgentConnections;
import io.lisops.agentgateway.connection.AgentRoute;
import io.lisops.agentgateway.connection.RouteLeaseRepository;
import io.lisops.agentgateway.protocol.MetricPayloadGuard;
import io.lisops.agentgateway.protocol.ProtocolFailure;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 机器身份保护的任务路由入口；HTTP 成功只表示写入连接，不表示执行成功。 */
@RestController
public final class TaskDispatchController {
    private final AgentConnections connections;
    private final RouteLeaseRepository routes;
    private final TaskControlClient remote;
    private final RuntimeProperties runtime;

    /** 注入连接、共享路由、精确实例传输和本实例身份。 @param connections 本地连接 @param routes 共享路由 @param remote 官方客户端 @param runtime 实例配置 */
    public TaskDispatchController(AgentConnections connections, RouteLeaseRepository routes, TaskControlClient remote, RuntimeProperties runtime) {
        this.connections = connections; this.routes = routes; this.remote = remote; this.runtime = runtime;
    }

    /** 校验权威领取响应并路由到精确连接。 @param claim 由控制面生成的领取结果 @return 仅含已发送标记 */
    @PostMapping("/internal/agent/v1/tasks/dispatch")
    public JsonNode dispatch(@RequestBody JsonNode claim) {
        AgentRoute owner = owner(claim);
        if (owner.gatewayId().equals(runtime.instanceId())) return connections.dispatchTask(owner, claim);
        return remote.forward(owner, Map.of("claim", claim, "connectionId", owner.connectionId(), "epoch", owner.epoch(),
                "recoveryGeneration", owner.recoveryGeneration()));
    }

    /** 跨网关转发不得自动跟随新连接，否则旧批准可能误投。 @param forwarded 原始领取结果及完整连接栅栏 @return 仅含已发送标记 */
    @PostMapping("/internal/agent/v1/tasks/dispatch/local")
    public JsonNode local(@RequestBody JsonNode forwarded) {
        try { MetricPayloadGuard.fields(forwarded, Set.of("claim", "connectionId", "epoch", "recoveryGeneration")); }
        catch (ProtocolFailure malformed) { throw invalid(); }
        AgentRoute owner = owner(forwarded.path("claim"));
        if (!owner.gatewayId().equals(runtime.instanceId()) || !owner.connectionId().equals(forwarded.path("connectionId").asText())
                || !owner.epoch().equals(forwarded.path("epoch").asText())
                || !owner.recoveryGeneration().equals(forwarded.path("recoveryGeneration").asText())) throw offline();
        return connections.dispatchTask(owner, forwarded.path("claim"));
    }

    /** 验证任务合同并核对当前代次和恢复代际。 @param claim 原始领取响应 @return 精确共享路由 */
    private AgentRoute owner(JsonNode claim) {
        try {
            MetricPayloadGuard.fields(claim, Set.of("accepted", "cancel", "dispatch", "agentId", "connectionEpoch", "reason"));
            if (!claim.path("accepted").isBoolean() || !claim.path("accepted").booleanValue() || !claim.path("cancel").isBoolean()) throw invalid();
            MetricPayloadGuard.entityId(claim.path("agentId")); TaskPayloadGuard.dispatch(claim.path("dispatch"));
        } catch (ProtocolFailure malformed) { throw invalid(); }
        AgentRoute owner = routes.current(claim.path("agentId").asText());
        if (owner == null || !claim.path("connectionEpoch").isIntegralNumber()
                || !owner.epoch().equals(claim.path("connectionEpoch").asText())
                || !owner.recoveryGeneration().equals(claim.path("dispatch").path("recoveryGeneration").asText())) throw offline();
        return owner;
    }
    /** 创建固定非法合同错误。 @return 安全的400异常 */
    private static ApiException invalid() { return new ApiException("INVALID_ARGUMENT", "任务派发参数无效", HttpStatus.BAD_REQUEST); }
    /** 创建当前路由失效错误。 @return 可重试的409异常 */
    private static ApiException offline() { return new ApiException("AGENT_OFFLINE", "任务目标当前离线或连接已变更", HttpStatus.CONFLICT); }
}
