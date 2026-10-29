package io.lisops.controlplane.agents.service.impl;

import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.repository.AgentRepository;
import io.lisops.controlplane.agents.service.AgentPresenceService;
import io.lisops.controlplane.agents.service.AgentRouteVerifier;
import io.lisops.controlplane.agents.validation.AgentText;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.foundation.security.TrustedRecovery;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 以服务端心跳、连接栅栏和事务事件维护探针在线状态。 */
@Service("agentPresenceService")
public class AgentPresenceServiceImpl implements AgentPresenceService {
    private final JdbcTemplate jdbc;
    private final AgentRepository agents;
    private final AgentRouteVerifier routes;
    private final TrustedRecovery recovery;
    private final AuditWriter audit;
    private final Clock clock;

    // 在线状态、持久事件和审计必须共享事务；若事件投递独立拆分，再调整依赖边界。
    /**
     * 注入身份、路由、恢复、审计和时钟依赖，状态与事件共享数据库事务。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param agents 持久化探针身份、凭据摘要和连接状态的仓储
     * @param routes 核对 Redis 租约与当前连接栅栏的组件
     * @param recovery 提供已验证签名清单与当前代际的恢复权威
     * @param audit 写入固定标识符事件的事务审计服务
     * @param clock 统一提供当前时刻的可替换时钟
     */
    public AgentPresenceServiceImpl(JdbcTemplate jdbc,AgentRepository agents,AgentRouteVerifier routes,TrustedRecovery recovery,AuditWriter audit,Clock clock) {
        this.jdbc=jdbc; this.agents=agents; this.routes=routes; this.recovery=recovery; this.audit=audit; this.clock=clock;
    }

    /**
     * 仅接受身份、连接代际、平台和租约均有效的心跳，使用服务端接收时间确认上线。
     *
     * @param request 带连接栅栏、平台及基础采集信息的心跳请求
     * @return 心跳是否被接受、最近有效接收时刻及当前在线状态
     */
    @Transactional
    public AgentTypes.Heartbeat heartbeat(AgentTypes.HeartbeatRequest request) {
        AgentText.requireBounded(request.hostname(),253);
        AgentText.requireBounded(request.agentVersion(),64);
        var identity=agents.secret(request.agentId());
        var connection=request.connection();
        if (!current(identity,connection) || identity.agent().platform()!=request.platform() || !routes.current(connection)) {
            return new AgentTypes.Heartbeat(false,identity.agent().lastValidHeartbeatAt(),identity.agent().status());
        }
        // 在线时间取平台接收时刻，不信任探针主机时钟或报文自带时间。
        Instant receivedAt=clock.instant();
        jdbc.update("""
                UPDATE agents SET status='ONLINE',last_valid_heartbeat_at=?,disconnect_reason='NONE',hostname=?,agent_version=?,
                    declared_capabilities=string_to_array(?,','),capabilities=string_to_array(?,','),updated_at=? WHERE id=? AND connection_epoch=?
                """,Timestamp.from(receivedAt),request.hostname(),request.agentVersion(),String.join(",",request.capabilities()),
                String.join(",",AgentCredentialServiceImpl.effective(request.capabilities())),Timestamp.from(receivedAt),request.agentId(),request.connectionEpoch());
        if (identity.agent().status()!=AgentTypes.Status.ONLINE) event(connection,"ONLINE","HEARTBEAT_CONFIRMED",receivedAt);
        return new AgentTypes.Heartbeat(true,receivedAt,AgentTypes.Status.ONLINE);
    }

    /**
     * 核对当前连接栅栏后转为离线，过时连接关闭请求不影响新连接。
     *
     * @param request 包含当前连接栅栏和断开原因的关闭请求
     * @return 该关闭请求是否仍匹配并作用于当前连接
     */
    @Transactional
    public AgentTypes.Accepted close(AgentTypes.Close request) {
        var identity=agents.secret(request.agentId());
        if (!current(identity,request.connection())) return new AgentTypes.Accepted(false);
        markOffline(identity,closeReason(request.reason()),clock.instant());
        return new AgentTypes.Accepted(true);
    }

    /**
     * 核对数据库身份是否仍与网关持有的连接身份一致。
     *
     * @param request 带当前凭据和连接栅栏的复核请求
     * @return 连接仍匹配当前恢复代际、凭据版本和网关身份时为 true
     */
    @Transactional
    public boolean validate(AgentTypes.Validation request) {
        return current(agents.secret(request.agentId()),request.connection());
    }

    /**
     * 要求调用方已有事务，使凭据变化产生的状态事件与身份写入一同提交。
     * @param change 不含秘密的原连接、前后状态及平台时刻
     */
    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void identityChanged(AgentTypes.PresenceChange change) {
        if ("REVOKED".equals(change.status()) || change.previousStatus()==AgentTypes.Status.ONLINE) event(change.connection(),change.status(),change.reason(),change.occurredAt());
    }

    /** 巡查所有持久化在线记录，按恢复代际、心跳时限和路由租约确定离线原因。 */
    @Transactional
    public void reconcile() {
        Instant now=clock.instant();
        String generation=recovery.current().generation();
        for (var identity:agents.online()) {
            var agent=identity.agent();
            String reason=offlineReason(identity,generation,now);
            if (reason!=null) markOffline(identity,reason,now);
        }
    }

    /**
     * 以当前恢复代际、严格 30 秒心跳边界及有效路由推导离线原因。
     *
     * @param identity 包含摘要、凭据版本和连接栅栏的内部探针身份快照
     * @param generation 目标身份或证明绑定的恢复代际
     * @param now 平台用于时限判断与持久化的当前时刻
     * @return 恢复隔离、心跳超时或路由丢失的固定原因；连接仍有效时为 null
     */
    private String offlineReason(AgentRepository.Secret identity,String generation,Instant now) {
        if (!generation.equals(identity.generation())) return "RECOVERY_ISOLATED";
        if (identity.agent().lastValidHeartbeatAt()==null || !now.isBefore(identity.agent().lastValidHeartbeatAt().plusSeconds(30))) return "HEARTBEAT_TIMEOUT";
        return routes.current(connection(identity)) ? null : "ROUTE_LOST";
    }

    /**
     * 用状态、代际及心跳时间做条件更新，避免巡查覆盖并发收到的新心跳。
     *
     * @param identity 包含摘要、凭据版本和连接栅栏的内部探针身份快照
     * @param reason 平台记录的固定连接关闭或状态变更原因
     * @param now 平台用于时限判断与持久化的当前时刻
     */
    private void markOffline(AgentRepository.Secret identity,String reason,Instant now) {
        var agent=identity.agent();
        // 同时比对旧心跳时间，防止扫描读取后收到新心跳却仍被误标离线。
        int changed=jdbc.update("""
                UPDATE agents SET status='OFFLINE',disconnect_reason=?,updated_at=? WHERE id=? AND status='ONLINE'
                    AND connection_epoch=? AND last_valid_heartbeat_at IS NOT DISTINCT FROM ?
                """,reason,Timestamp.from(now),agent.id(),agent.connectionEpoch(),agent.lastValidHeartbeatAt()==null?null:Timestamp.from(agent.lastValidHeartbeatAt()));
        if (changed==1) event(connection(identity),"OFFLINE",reason,now);
    }

    /**
     * 同时核对恢复代际、撤销状态、连接序号、凭据版本和具体网关连接。
     *
     * @param identity 包含摘要、凭据版本和连接栅栏的内部探针身份快照
     * @param connection 探针、网关、连接、连接代际及恢复代际组成的栅栏
     * @return 恢复代际、凭据版本、撤销状态和具体连接栅栏全部匹配时为 true
     */
    private boolean current(AgentRepository.Secret identity,AgentTypes.Connection connection) {
        return recovery.current().generation().equals(connection.recoveryGeneration()) && identity.generation().equals(connection.recoveryGeneration())
                && identity.agent().revokedAt()==null && identity.agent().connectionEpoch()==connection.connectionEpoch()
                && identity.credentialVersion()==identity.connectionCredentialVersion()
                && connection.gatewayId().equals(identity.gatewayId()) && connection.connectionId().equals(identity.connectionId());
    }
    /**
     * 从持久化身份还原用于路由验证与状态事件的连接栅栏。
     *
     * @param identity 包含摘要、凭据版本和连接栅栏的内部探针身份快照
     * @return 从内部身份提取的网关、连接与双重代际栅栏
     */
    private static AgentTypes.Connection connection(AgentRepository.Secret identity) {
        return new AgentTypes.Connection(identity.agent().id(),identity.gatewayId(),identity.connectionId(),identity.agent().connectionEpoch(),identity.generation());
    }
    /**
     * 在当前事务写入持久状态事件和固定标识符审计，任一失败均回滚。
     *
     * @param connection 探针、网关、连接、连接代际及恢复代际组成的栅栏
     * @param status 需要记录或展示的探针在线生命周期状态
     * @param reason 平台记录的固定连接关闭或状态变更原因
     * @param now 平台用于时限判断与持久化的当前时刻
     */
    private void event(AgentTypes.Connection connection,String status,String reason,Instant now) {
        jdbc.update("INSERT INTO agent_presence_outbox(id,agent_id,connection_epoch,status,reason,occurred_at) VALUES (?,?,?,?,?,?)",
                UUID.randomUUID(),connection.agentId(),connection.connectionEpoch(),status,reason,Timestamp.from(now));
        audit.event("agent-gateway","agent:"+status.toLowerCase(java.util.Locale.ROOT),connection.agentId().toString(),"SUCCESS");
    }
    /**
     * 将外部关闭原因限制为已知枚举，其余统一归为普通断开。
     *
     * @param supplied 外部传入的连接关闭原因，未知值统一归为普通关闭
     * @return 允许的固定原因；未知输入统一返回 CONNECTION_CLOSED
     */
    private static String closeReason(String supplied) {
        return Set.of("HEARTBEAT_TIMEOUT","CREDENTIAL_REVOKED","CREDENTIAL_ROTATED","CONNECTION_REPLACED","ROUTE_LOST").contains(supplied)
                ? supplied : "CONNECTION_CLOSED";
    }
}
