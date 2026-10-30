package io.lisops.controlplane.agents.controller;

import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.service.AgentCredentialService;
import io.lisops.controlplane.agents.service.AgentEpochAllocator;
import io.lisops.controlplane.agents.service.AgentPresenceService;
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
    /**
     * 注入身份、代际分配和在线状态服务，承接网关内部调用。
     *
     * @param credentials 探针凭据认证与引导注册服务
     * @param allocator 持久化且支持幂等重试的连接代际分配服务
     * @param presence 基于服务端心跳与路由权威维护在线状态的服务
     */
    public AgentInternalController(AgentCredentialService credentials,AgentEpochAllocator allocator,AgentPresenceService presence) {
        this.credentials=credentials; this.allocator=allocator; this.presence=presence;
    }
    /**
     * 接收受机器边界保护的引导注册请求并返回新探针身份。
     *
     * @param request 一次性引导注册请求，包含目标主机、平台和声明能力
     * @return 包含本次新凭据明文的身份响应，调用方应安全保存且不得记录日志
     */
    @PostMapping("/internal/agent/v1/register")
    public AgentTypes.Identity register(@Valid @RequestBody AgentTypes.Registration request) { return credentials.register(request); }
    /**
     * 向网关返回经过当前代际与凭据校验的探针身份。
     *
     * @param request 待验证探针标识及完整身份凭据
     * @return 已通过当前代际与摘要校验的探针身份及凭据版本
     */
    @PostMapping("/internal/agent/v1/authenticate")
    public AgentTypes.Authenticated authenticate(@Valid @RequestBody AgentTypes.Authentication request) { return credentials.authenticate(request); }
    /**
     * 为网关连接分配可持久化、可幂等重试的连接代际。
     *
     * @param request 带请求标识的连接分配请求，用于幂等重试
     * @return 本请求唯一持久化的连接代际与恢复代际
     */
    @PostMapping("/internal/agent/v1/connections/allocate")
    public AgentTypes.Allocated allocate(@Valid @RequestBody AgentTypes.Allocation request) { return allocator.allocate(request); }
    /**
     * 将网关已校验的心跳提交在线状态事务处理。
     *
     * @param request 带连接栅栏、平台及基础采集信息的心跳请求
     * @return 心跳是否被接受、最近有效接收时刻及当前在线状态
     */
    @PostMapping("/internal/agent/v1/connections/heartbeat")
    public AgentTypes.Heartbeat heartbeat(@Valid @RequestBody AgentTypes.HeartbeatRequest request) { return presence.heartbeat(request); }
    /**
     * 仅关闭仍匹配当前连接栅栏的探针连接记录。
     *
     * @param request 包含当前连接栅栏和断开原因的关闭请求
     * @return 该关闭请求是否仍匹配并作用于当前连接
     */
    @PostMapping("/internal/agent/v1/connections/close")
    public AgentTypes.Accepted close(@Valid @RequestBody AgentTypes.Close request) { return presence.close(request); }
    /**
     * 重新认证凭据后核对连接身份，阻止轮换、撤销或替换后的旧连接继续使用。
     *
     * @param request 带当前凭据和连接栅栏的复核请求
     * @return 凭据和连接栅栏当前是否有效的复核结论
     */
    @PostMapping("/internal/agent/v1/connections/validate")
    public AgentTypes.Valid validate(@Valid @RequestBody AgentTypes.Validation request) {
        credentials.authenticate(new AgentTypes.Authentication(request.agentId(),request.credential()));
        return new AgentTypes.Valid(presence.validate(request));
    }
}
