package io.lisops.controlplane.agents.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.integration.AgentProbeClient;
import io.lisops.controlplane.agents.service.AgentManagementService;
import io.lisops.controlplane.agents.service.AgentProbeService;
import org.springframework.stereotype.Service;

/** 协调探测前后的权限和连接复核，远程挑战由现有网关客户端承担。 */
@Service("agentProbeService")
public class AgentProbeServiceImpl implements AgentProbeService {
    private final AgentManagementService agents;
    private final AgentProbeClient probes;
    /**
     * 复用授权管理与远程挑战入口。
     * @param agents 当前探针及主机资源权限
     * @param probes 具有响应边界的网关客户端
     */
    public AgentProbeServiceImpl(AgentManagementService agents,AgentProbeClient probes) {
        this.agents=agents; this.probes=probes;
    }
    /**
     * 校验当前主机访问权与在线连接，在探测返回前重新核对连接代次，避免撤权或换连接后泄露结果。
     *
     * {@inheritDoc}
     */
    @Override
    public AgentTypes.Probe probe(EntityId id) {
        var agent=agents.find(id);
        if (agent.status()!=AgentTypes.Status.ONLINE) throw new io.lisops.foundation.http.ApiException("AGENT_OFFLINE","探针当前离线",org.springframework.http.HttpStatus.CONFLICT);
        var probe=probes.probe(id);
        // 探测期间可能撤权、吊销或换连接，响应前必须重新核对当前权威。
        var current=agents.find(id);
        if (current.status()!=AgentTypes.Status.ONLINE || current.connectionEpoch()!=probe.connectionEpoch()) {
            throw new io.lisops.foundation.http.ApiException("AGENT_CONNECTION_CHANGED","探针连接已变化，请重试",org.springframework.http.HttpStatus.CONFLICT);
        }
        return probe;
    }
}
