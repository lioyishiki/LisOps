package io.lisops.controlplane.agents;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 为探针网关提供注册、认证、连接分配和在线状态内部接口。 */
@RestController
public class AgentInternalController {
    private final AgentCredentialService credentials;
    private final AgentEpochAllocator allocator;
    private final AgentPresenceService presence;
    /** 注入身份、代际分配和在线状态服务，承接网关内部调用。 */
    public AgentInternalController(AgentCredentialService credentials,AgentEpochAllocator allocator,AgentPresenceService presence) {
        this.credentials=credentials; this.allocator=allocator; this.presence=presence;
    }
    /** 接收受机器边界保护的引导注册请求并返回新探针身份。 */
    @PostMapping("/internal/agent/v1/register")
    public AgentTypes.Identity register(@Valid @RequestBody AgentTypes.Registration request) { return credentials.register(request); }
    /** 向网关返回经过当前代际与凭据校验的探针身份。 */
    @PostMapping("/internal/agent/v1/authenticate")
    public AgentTypes.Authenticated authenticate(@Valid @RequestBody AgentTypes.Authentication request) { return credentials.authenticate(request); }
    /** 为网关连接分配可持久化、可幂等重试的连接代际。 */
    @PostMapping("/internal/agent/v1/connections/allocate")
    public AgentTypes.Allocated allocate(@Valid @RequestBody AgentTypes.Allocation request) { return allocator.allocate(request); }
    /** 将网关已校验的心跳提交在线状态事务处理。 */
    @PostMapping("/internal/agent/v1/connections/heartbeat")
    public AgentTypes.Heartbeat heartbeat(@Valid @RequestBody AgentTypes.HeartbeatRequest request) { return presence.heartbeat(request); }
    /** 仅关闭仍匹配当前连接栅栏的探针连接记录。 */
    @PostMapping("/internal/agent/v1/connections/close")
    public AgentTypes.Accepted close(@Valid @RequestBody AgentTypes.Close request) { return presence.close(request); }
    /** 重新认证凭据后核对连接身份，阻止轮换、撤销或替换后的旧连接继续使用。 */
    @PostMapping("/internal/agent/v1/connections/validate")
    public AgentTypes.Valid validate(@Valid @RequestBody AgentTypes.Validation request) {
        credentials.authenticate(new AgentTypes.Authentication(request.agentId(),request.credential()));
        return new AgentTypes.Valid(presence.validate(request));
    }
}
