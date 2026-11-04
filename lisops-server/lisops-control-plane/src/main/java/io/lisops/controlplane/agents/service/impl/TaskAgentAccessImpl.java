package io.lisops.controlplane.agents.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskTransportTypes;
import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.dto.TaskAgentRoute;
import io.lisops.controlplane.agents.mapper.TaskAgentMapper;
import io.lisops.controlplane.agents.service.TaskAgentAccess;
import io.lisops.controlplane.agents.service.AgentRouteVerifier;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.TrustedRecovery;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** 在探针业务边界复验平台、恢复代际、凭据与Redis路由租约。 */
@Service
public class TaskAgentAccessImpl implements TaskAgentAccess {
    private final TaskAgentMapper mapper;
    private final AgentRouteVerifier routes;
    private final TrustedRecovery recovery;
    /**
     * 注入既有身份权威。
     * @param mapper 探针查询
     * @param routes 现有路由租约
     * @param recovery 外部恢复权威
     */
    public TaskAgentAccessImpl(TaskAgentMapper mapper,AgentRouteVerifier routes,TrustedRecovery recovery) {
        this.mapper=mapper;this.routes=routes;this.recovery=recovery;
    }
    /** 仅允许当前代际具备任务能力的 Linux 探针作为执行目标。 {@inheritDoc} */
    @Override public void requireLinux(EntityId host,String generation) {
        if(!recovery.current().generation().equals(generation)||mapper.linux(host,generation)==0)
            throw new ApiException("TASK_PLATFORM_UNSUPPORTED","任务执行仅支持有效 Linux 探针",HttpStatus.CONFLICT);
    }
    /** 以持久心跳和当前连接租约共同确认可达路由。 {@inheritDoc} */
    @Override public TaskAgentRoute route(EntityId host,String generation) {
        requireLinux(host,generation);var route=mapper.route(host,generation);
        if(route==null)return null;
        return routes.current(new AgentTypes.Connection(route.agentId(),route.gatewayId(),route.connectionId(),route.connectionEpoch(),generation))?route:null;
    }
    /** 完整复核回执的探针、主机、凭据、连接和恢复代际。 {@inheritDoc} */
    @Override public boolean currentReport(TaskTransportTypes.Report report) {
        return recovery.current().generation().equals(report.recoveryGeneration()) && mapper.report(report)==1
                && routes.current(new AgentTypes.Connection(report.agentId(),report.gatewayId(),report.connectionId(),report.connectionEpoch(),report.recoveryGeneration()));
    }
}
