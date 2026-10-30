package io.lisops.controlplane.metrics.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.service.AgentRouteVerifier;
import io.lisops.controlplane.metrics.mapper.MetricIdentityMapper;
import io.lisops.controlplane.metrics.repository.MetricReceiptRepository;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import io.lisops.foundation.security.TrustedRecovery;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 在接收、确认和返回成功之前复核主机、凭据和连接权威。 */
@Component
public class MetricIdentityGuard {
    private final MetricIdentityMapper mapper;
    private final TrustedRecovery recovery;
    private final AgentRouteVerifier routes;

    /**
     * 注入身份权威和当前路由验证器。
     * @param mapper 参与原业务事务的持久化映射
     * @param recovery 当前签名恢复代际
     * @param routes 当前网关路由租约验证
     */
    public MetricIdentityGuard(MetricIdentityMapper mapper,TrustedRecovery recovery,AgentRouteVerifier routes) {
        this.mapper=mapper; this.recovery=recovery; this.routes=routes;
    }

    /**
     * 验证转交上下文与当前连接完全一致，不更新在线租约。
     * @param request 可信机器边界收到的批次
     * @throws ApiException 主机、身份、凭据或路由已经失效
     */
    public void requireCurrent(MetricTypes.Ingest request) {
        requireActive(request.hostId(),request.agentId());
        Integer matching=mapper.countCurrent(request);
        AgentTypes.Connection connection=new AgentTypes.Connection(request.agentId(),request.gatewayId(),request.connectionId(),
                request.connectionEpoch(),request.recoveryGeneration());
        if (matching==null || matching!=1 || !recovery.current().generation().equals(request.recoveryGeneration()) || !routes.current(connection)) {
            throw invalid();
        }
    }

    /**
     * 查询和规则只读校验主机与探针绑定，不要求探针在线。
     * @param hostId 已授权主机
     * @param agentId 明确探针
     * @throws ApiException 绑定失效、撤销或恢复代际改变
     */
    public void requireActive(EntityId hostId,EntityId agentId) {
        Integer matching=mapper.countActive(hostId,agentId,recovery.current().generation());
        if (matching==null || matching!=1) throw invalid();
    }

    /**
     * 在短数据库事务内锁定身份，防止撤销/轮换与确认同时越过授权边界。
     * @param receipt 已预留的接收元数据
     * @return 当前身份仍匹配首次接收的凭据版本及恢复代际时为 true
     */
    public boolean lockActive(MetricReceiptRepository.Receipt receipt) {
        if (!recovery.current().generation().equals(receipt.recoveryGeneration())) return false;
        return !mapper.lockActive(receipt.hostId(),receipt.agentId(),receipt.credentialVersion(),receipt.recoveryGeneration()).isEmpty();
    }

    /**
     * 返回不暴露内部身份细节的固定拒绝。
     * @return 冲突业务异常
     */
    private static ApiException invalid() {
        return new ApiException("AGENT_IDENTITY_INVALID","探针身份或当前连接已经失效",HttpStatus.CONFLICT);
    }
}
