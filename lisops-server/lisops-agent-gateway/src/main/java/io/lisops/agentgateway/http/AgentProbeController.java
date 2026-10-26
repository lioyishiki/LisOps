package io.lisops.agentgateway.http;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.agentgateway.auth.AgentControlClient;
import io.lisops.agentgateway.connection.AgentConnections;
import io.lisops.agentgateway.connection.AgentRoute;
import io.lisops.agentgateway.connection.RouteLeaseRepository;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 按共享路由把内部探测投递到精确连接归属网关。 */
@RestController
public final class AgentProbeController {
    private final AgentConnections connections;
    private final RouteLeaseRepository routes;
    private final AgentControlClient control;
    private final RuntimeProperties runtime;
    /** 绑定本地会话、共享路由、跨网关客户端及当前实例标识。 */
    public AgentProbeController(AgentConnections connections, RouteLeaseRepository routes, AgentControlClient control, RuntimeProperties runtime) {
        this.connections = connections; this.routes = routes; this.control = control; this.runtime = runtime;
    }

    /** 查询当前路由；本地连接直接探测，其余按完整连接身份跨网关转发。 */
    @PostMapping(value = "/internal/agent/v1/probe", consumes = "application/json")
    public JsonNode probe(@Valid @RequestBody ProbeRequest request) {
        AgentRoute owner = routes.current(request.agentId());
        if (owner == null) throw offline();
        if (owner.gatewayId().equals(runtime.instanceId())) return connections.probe(owner, request.nonce());
        return control.remoteProbe(owner, Map.of("agentId", owner.agentId(), "nonce", request.nonce(),
                "connectionId", owner.connectionId(), "epoch", owner.epoch(), "recoveryGeneration", owner.recoveryGeneration()));
    }

    /** 要求路由仍属于本实例且连接栅栏全部匹配，防止迟到转发命中新连接。 */
    @PostMapping(value = "/internal/agent/v1/probe/local", consumes = "application/json")
    public JsonNode local(@Valid @RequestBody LocalProbeRequest request) {
        AgentRoute owner = routes.current(request.agentId());
        if (owner == null || !owner.gatewayId().equals(runtime.instanceId()) || !owner.connectionId().equals(request.connectionId())
                || !owner.epoch().equals(request.epoch()) || !owner.recoveryGeneration().equals(request.recoveryGeneration())) throw offline();
        return connections.probe(owner, request.nonce());
    }

    /** 平台发起探测所需的探针标识及随机挑战。 */
    public record ProbeRequest(@NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}") String agentId,
                               @NotBlank @Pattern(regexp = "[A-Za-z0-9._:-]{1,128}") String nonce) {}
    /** 跨网关转发的探测请求，额外携带连接、代次和恢复世代防止误投。 */
    public record LocalProbeRequest(@NotBlank @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._:-]{0,127}") String agentId,
                                    @NotBlank @Pattern(regexp = "[A-Za-z0-9._:-]{1,128}") String nonce,
                                    @NotBlank @Pattern(regexp = "[A-Za-z0-9._:-]{1,128}") String connectionId,
                                    @NotBlank @Pattern(regexp = "[1-9][0-9]{0,15}") String epoch,
                                    @NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{43}") String recoveryGeneration) {}
    /** 生成统一探针离线或恢复中错误。 */
    private static ApiException offline() { return new ApiException("AGENT_OFFLINE", "探针当前离线或连接正在恢复", HttpStatus.CONFLICT); }
}
