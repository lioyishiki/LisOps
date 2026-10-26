package io.lisops.controlplane.agents;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 向已授权用户提供探针查询、身份管理和连通探测接口。 */
@RestController
@RequestMapping("/api/v1/agents")
public class AgentController {
    private final AgentManagementService service;
    private final AgentProbeClient probes;
    /** 注入探针管理与网关探测服务，保持 HTTP 接口与业务规则分离。 */
    public AgentController(AgentManagementService service,AgentProbeClient probes) { this.service=service; this.probes=probes; }
    /** 按分页、状态及排序条件返回当前用户可见的探针。 */
    @GetMapping
    @RequiresAction("host:read")
    public ApiResponse<AgentTypes.Page> page(@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size,
                                            @RequestParam(required=false) AgentTypes.Status status,@RequestParam(defaultValue="createdAt") String sort,
                                            @RequestParam(name="order",defaultValue="desc") String direction) {
        return ApiResponse.success(service.page(new AgentRepository.Filter(page,size,status,sort,direction)));
    }
    /** 查询单个探针，并在服务层核对其所属主机授权。 */
    @GetMapping("/{id}")
    @RequiresAction("host:read")
    public ApiResponse<AgentTypes.Agent> find(@PathVariable UUID id) { return ApiResponse.success(service.find(id)); }
    /** 校验请求后修改已授权探针的显示名称。 */
    @PatchMapping("/{id}")
    @RequiresAction("host:write")
    public ApiResponse<AgentTypes.Agent> rename(@PathVariable UUID id,@Valid @RequestBody AgentTypes.Rename request) { return ApiResponse.success(service.rename(id,request)); }
    /** 轮换探针凭据，新明文仅在本次响应中返回。 */
    @PostMapping("/{id}/credentials/rotate")
    @RequiresAction("credential:issue")
    public ApiResponse<AgentTypes.Identity> rotate(@PathVariable UUID id) { return ApiResponse.success(service.rotate(id)); }
    /** 撤销已授权探针身份，使后续认证和旧连接校验失败。 */
    @PostMapping("/{id}/revoke")
    @RequiresAction("credential:revoke")
    public ApiResponse<AgentTypes.Agent> revoke(@PathVariable UUID id) { return ApiResponse.success(service.revoke(id)); }
    /** 执行随机挑战探测，并在返回前重查主机权限、在线状态和连接代际。 */
    @PostMapping("/{id}/probe")
    @RequiresAction("host:read")
    public ApiResponse<AgentTypes.Probe> probe(@PathVariable UUID id) {
        var agent=service.find(id);
        if (agent.status()!=AgentTypes.Status.ONLINE) throw new io.lisops.foundation.http.ApiException("AGENT_OFFLINE","探针当前离线",org.springframework.http.HttpStatus.CONFLICT);
        var probe=probes.probe(id);
        // 探测期间可能撤权、吊销或换连接，响应前必须重新核对当前权威。
        var current=service.find(id);
        if (current.status()!=AgentTypes.Status.ONLINE || current.connectionEpoch()!=probe.connectionEpoch()) {
            throw new io.lisops.foundation.http.ApiException("AGENT_CONNECTION_CHANGED","探针连接已变化，请重试",org.springframework.http.HttpStatus.CONFLICT);
        }
        return ApiResponse.success(probe);
    }
}
