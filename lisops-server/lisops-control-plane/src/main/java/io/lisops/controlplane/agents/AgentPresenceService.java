package io.lisops.controlplane.agents;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.foundation.security.TrustedRecovery;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentPresenceService {
    private final JdbcTemplate jdbc;
    private final AgentRepository agents;
    private final AgentRouteVerifier routes;
    private final TrustedRecovery recovery;
    private final AuditWriter audit;
    private final Clock clock;

    // Presence changes, durable events and audit share the same transaction; revisit grouping if event delivery is split out.
    public AgentPresenceService(JdbcTemplate jdbc,AgentRepository agents,AgentRouteVerifier routes,TrustedRecovery recovery,AuditWriter audit,Clock clock) {
        this.jdbc=jdbc; this.agents=agents; this.routes=routes; this.recovery=recovery; this.audit=audit; this.clock=clock;
    }

    @Transactional
    public AgentTypes.Heartbeat heartbeat(AgentTypes.HeartbeatRequest request) {
        AgentText.requireBounded(request.hostname(),253);
        AgentText.requireBounded(request.agentVersion(),64);
        var identity=agents.secret(request.agentId());
        var connection=request.connection();
        if (!current(identity,connection) || identity.agent().platform()!=request.platform() || !routes.current(connection)) {
            return new AgentTypes.Heartbeat(false,identity.agent().lastValidHeartbeatAt(),identity.agent().status());
        }
        Instant receivedAt=clock.instant();
        jdbc.update("""
                UPDATE agents SET status='ONLINE',last_valid_heartbeat_at=?,disconnect_reason='NONE',hostname=?,agent_version=?,
                    declared_capabilities=string_to_array(?,','),capabilities=string_to_array(?,','),updated_at=? WHERE id=? AND connection_epoch=?
                """,Timestamp.from(receivedAt),request.hostname(),request.agentVersion(),String.join(",",request.capabilities()),
                String.join(",",AgentCredentialService.effective(request.capabilities())),Timestamp.from(receivedAt),request.agentId(),request.connectionEpoch());
        if (identity.agent().status()!=AgentTypes.Status.ONLINE) event(connection,"ONLINE","HEARTBEAT_CONFIRMED",receivedAt);
        return new AgentTypes.Heartbeat(true,receivedAt,AgentTypes.Status.ONLINE);
    }

    @Transactional
    public AgentTypes.Accepted close(AgentTypes.Close request) {
        var identity=agents.secret(request.agentId());
        if (!current(identity,request.connection())) return new AgentTypes.Accepted(false);
        markOffline(identity,closeReason(request.reason()),clock.instant());
        return new AgentTypes.Accepted(true);
    }

    @Transactional
    public boolean validate(AgentTypes.Validation request) {
        return current(agents.secret(request.agentId()),request.connection());
    }

    @Transactional(propagation=org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void identityChanged(AgentRepository.Secret identity,String status,String reason,Instant now) {
        if ("REVOKED".equals(status) || identity.agent().status()==AgentTypes.Status.ONLINE) event(connection(identity),status,reason,now);
    }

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

    private String offlineReason(AgentRepository.Secret identity,String generation,Instant now) {
        if (!generation.equals(identity.generation())) return "RECOVERY_ISOLATED";
        if (identity.agent().lastValidHeartbeatAt()==null || !now.isBefore(identity.agent().lastValidHeartbeatAt().plusSeconds(30))) return "HEARTBEAT_TIMEOUT";
        return routes.current(connection(identity)) ? null : "ROUTE_LOST";
    }

    private void markOffline(AgentRepository.Secret identity,String reason,Instant now) {
        var agent=identity.agent();
        int changed=jdbc.update("""
                UPDATE agents SET status='OFFLINE',disconnect_reason=?,updated_at=? WHERE id=? AND status='ONLINE'
                    AND connection_epoch=? AND last_valid_heartbeat_at IS NOT DISTINCT FROM ?
                """,reason,Timestamp.from(now),agent.id(),agent.connectionEpoch(),agent.lastValidHeartbeatAt()==null?null:Timestamp.from(agent.lastValidHeartbeatAt()));
        if (changed==1) event(connection(identity),"OFFLINE",reason,now);
    }

    private boolean current(AgentRepository.Secret identity,AgentTypes.Connection connection) {
        return recovery.current().generation().equals(connection.recoveryGeneration()) && identity.generation().equals(connection.recoveryGeneration())
                && identity.agent().revokedAt()==null && identity.agent().connectionEpoch()==connection.connectionEpoch()
                && identity.credentialVersion()==identity.connectionCredentialVersion()
                && connection.gatewayId().equals(identity.gatewayId()) && connection.connectionId().equals(identity.connectionId());
    }
    private static AgentTypes.Connection connection(AgentRepository.Secret identity) {
        return new AgentTypes.Connection(identity.agent().id(),identity.gatewayId(),identity.connectionId(),identity.agent().connectionEpoch(),identity.generation());
    }
    private void event(AgentTypes.Connection connection,String status,String reason,Instant now) {
        jdbc.update("INSERT INTO agent_presence_outbox(id,agent_id,connection_epoch,status,reason,occurred_at) VALUES (?,?,?,?,?,?)",
                UUID.randomUUID(),connection.agentId(),connection.connectionEpoch(),status,reason,Timestamp.from(now));
        audit.event("agent-gateway","agent:"+status.toLowerCase(java.util.Locale.ROOT),connection.agentId().toString(),"SUCCESS");
    }
    private static String closeReason(String supplied) {
        return Set.of("HEARTBEAT_TIMEOUT","CREDENTIAL_REVOKED","CREDENTIAL_ROTATED","CONNECTION_REPLACED","ROUTE_LOST").contains(supplied)
                ? supplied : "CONNECTION_CLOSED";
    }
}
