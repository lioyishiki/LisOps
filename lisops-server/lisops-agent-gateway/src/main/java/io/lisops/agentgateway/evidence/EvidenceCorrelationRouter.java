package io.lisops.agentgateway.evidence;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.agentgateway.auth.AgentControlClient;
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

/** 为受内部机器身份保护的诊断请求选择精确网关，防止跨连接或旧代次误投。 */
@RestController
public final class EvidenceCorrelationRouter {
    private final AgentConnections connections;
    private final RouteLeaseRepository routes;
    private final AgentControlClient control;
    private final RuntimeProperties runtime;

    /**
     * 注入本地连接、共享路由和可信内部客户端。
     * @param connections 当前实例的连接管理器
     * @param routes Redis 共享连接租约
     * @param control 按内部身份跨网关调用的客户端
     * @param runtime 当前网关实例标识
     */
    public EvidenceCorrelationRouter(AgentConnections connections, RouteLeaseRepository routes, AgentControlClient control, RuntimeProperties runtime) {
        this.connections = connections; this.routes = routes; this.control = control; this.runtime = runtime;
    }

    /**
     * 根据当前路由发送采集请求，保持原始授权、期限和关联标识。
     * @param request 控制面签发的类型化请求
     * @return 原始当前连接的已校验响应
     * @throws ApiException 当前探针没有可信路由或连接代次不同
     */
    @PostMapping(value = "/internal/agent/v1/evidence", consumes = "application/json")
    public JsonNode collect(@RequestBody JsonNode request) {
        validate(request);
        AgentRoute owner = routes.current(request.path("agentId").asText());
        requireOwner(owner, request);
        if (owner.gatewayId().equals(runtime.instanceId())) return connections.evidence(owner, request);
        return control.remoteEvidence(owner, Map.of("request", request, "connectionId", owner.connectionId(),
                "epoch", owner.epoch(), "recoveryGeneration", owner.recoveryGeneration()));
    }

    /**
     * 跨实例转发必须匹配原始连接栅栏，不能自动改投更新的连接。
     * @param forwarded 携带原始请求及精确连接身份的内部对象
     * @return 当前本地连接的诊断响应
     * @throws ApiException 连接归属或栅栏发生改变
     */
    @PostMapping(value = "/internal/agent/v1/evidence/local", consumes = "application/json")
    public JsonNode local(@RequestBody JsonNode forwarded) {
        try { MetricPayloadGuard.fields(forwarded, Set.of("request", "connectionId", "epoch", "recoveryGeneration")); }
        catch (ProtocolFailure invalid) { throw invalidRequest(); }
        JsonNode request = forwarded.path("request");
        validate(request);
        AgentRoute owner = routes.current(request.path("agentId").asText());
        requireOwner(owner, request);
        if (!owner.gatewayId().equals(runtime.instanceId()) || !owner.connectionId().equals(forwarded.path("connectionId").asText())
                || !owner.epoch().equals(forwarded.path("epoch").asText())
                || !owner.recoveryGeneration().equals(forwarded.path("recoveryGeneration").asText())) throw offline();
        return connections.evidence(owner, request);
    }

    /**
     * 核对请求针对的代次和恢复代际，不以用户参数替换路由身份。
     * @param owner 当前可信共享路由，可能为空
     * @param request 已校验采集请求
     * @throws ApiException 路由缺失或身份不匹配
     */
    private static void requireOwner(AgentRoute owner, JsonNode request) {
        if (owner == null || !owner.epoch().equals(request.path("connectionEpoch").asText())
                || !owner.recoveryGeneration().equals(request.path("authorization").path("recoveryGeneration").asText())) throw offline();
    }

    /**
     * 将内部HTTP载荷校验失败映射为明确的400响应，而不是未处理异常。
     * @param request 待检查的请求
     * @throws ApiException 受控字段或期限不合法
     */
    private static void validate(JsonNode request) {
        try { EvidenceRequestGuard.validate(request); }
        catch (ProtocolFailure invalid) { throw invalidRequest(); }
    }

    /**
     * 统一构造安全的请求校验错误。
     * @return 不包含原始参数的400异常
     */
    private static ApiException invalidRequest() { return new ApiException("INVALID_ARGUMENT", "诊断请求参数或期限无效", HttpStatus.BAD_REQUEST); }

    /**
     * 创建不泄露路由内部信息的统一错误。
     * @return 探针离线或连接恢复中的业务异常
     */
    private static ApiException offline() { return new ApiException("AGENT_OFFLINE", "探针当前离线或连接正在恢复", HttpStatus.CONFLICT); }
}
