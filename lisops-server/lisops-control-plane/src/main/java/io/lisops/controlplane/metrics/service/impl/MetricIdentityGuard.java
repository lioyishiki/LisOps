package io.lisops.controlplane.metrics.service.impl;

import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.service.AgentRouteVerifier;
import io.lisops.controlplane.metrics.repository.MetricReceiptRepository;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import io.lisops.foundation.security.TrustedRecovery;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 在接收、确认和返回成功之前复核主机、凭据和连接权威。 */
@Component
public class MetricIdentityGuard {
    private final JdbcTemplate jdbc;
    private final TrustedRecovery recovery;
    private final AgentRouteVerifier routes;

    /**
     * 注入身份权威和当前路由验证器。
     * @param jdbc 权威数据库入口
     * @param recovery 当前签名恢复代际
     * @param routes 当前网关路由租约验证
     */
    public MetricIdentityGuard(JdbcTemplate jdbc,TrustedRecovery recovery,AgentRouteVerifier routes) {
        this.jdbc=jdbc; this.recovery=recovery; this.routes=routes;
    }

    /**
     * 验证转交上下文与当前连接完全一致，不更新在线租约。
     * @param request 可信机器边界收到的批次
     * @throws ApiException 主机、身份、凭据或路由已经失效
     */
    public void requireCurrent(MetricTypes.Ingest request) {
        requireActive(request.hostId(),request.agentId());
        Integer matching=jdbc.queryForObject("""
                SELECT count(*) FROM agents WHERE id=? AND host_id=? AND credential_version=?
                  AND connection_credential_version=? AND connection_epoch=? AND gateway_id=? AND connection_id=?
                  AND recovery_generation=? AND revoked_at IS NULL
                """,Integer.class,request.agentId(),request.hostId(),request.credentialVersion(),request.credentialVersion(),
                request.connectionEpoch(),request.gatewayId(),request.connectionId(),request.recoveryGeneration());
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
    public void requireActive(UUID hostId,UUID agentId) {
        Integer matching=jdbc.queryForObject("""
                SELECT count(*) FROM agents a JOIN hosts h ON h.id=a.host_id
                WHERE a.id=? AND a.host_id=? AND a.revoked_at IS NULL AND h.deleted_at IS NULL AND a.recovery_generation=?
                """,Integer.class,agentId,hostId,recovery.current().generation());
        if (matching==null || matching!=1) throw invalid();
    }

    /**
     * 在短数据库事务内锁定身份，防止撤销/轮换与确认同时越过授权边界。
     * @param receipt 已预留的接收元数据
     * @return 当前身份仍匹配首次接收的凭据版本及恢复代际时为 true
     */
    public boolean lockActive(MetricReceiptRepository.Receipt receipt) {
        if (!recovery.current().generation().equals(receipt.recoveryGeneration())) return false;
        return !jdbc.query("""
                SELECT a.id FROM agents a JOIN hosts h ON h.id=a.host_id WHERE a.id=? AND a.host_id=?
                  AND a.credential_version=? AND a.recovery_generation=? AND a.revoked_at IS NULL AND h.deleted_at IS NULL
                FOR SHARE OF a,h
                """,(row,index)->row.getObject(1,UUID.class),receipt.agentId(),receipt.hostId(),receipt.credentialVersion(),
                receipt.recoveryGeneration()).isEmpty();
    }

    /**
     * 返回不暴露内部身份细节的固定拒绝。
     * @return 冲突业务异常
     */
    private static ApiException invalid() {
        return new ApiException("AGENT_IDENTITY_INVALID","探针身份或当前连接已经失效",HttpStatus.CONFLICT);
    }
}
