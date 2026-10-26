package io.lisops.controlplane.agents;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.TrustedRecovery;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentEpochAllocator {
    private static final long MAX_EPOCH=9007199254740991L;
    private final JdbcTemplate jdbc;
    private final AgentCredentialService credentials;
    private final TrustedRecovery recovery;
    private final AuditWriter audit;

    public AgentEpochAllocator(JdbcTemplate jdbc,AgentCredentialService credentials,TrustedRecovery recovery,AuditWriter audit) {
        this.jdbc=jdbc; this.credentials=credentials; this.recovery=recovery; this.audit=audit;
    }

    @Transactional
    public AgentTypes.Allocated allocate(AgentTypes.Allocation request) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)",String.class,
                request.requestId().getMostSignificantBits() ^ request.requestId().getLeastSignificantBits());
        var identity=credentials.authenticate(new AgentTypes.Authentication(request.agentId(),request.credential()));
        if (!identity.recoveryGeneration().equals(request.recoveryGeneration())) throw AgentCredentialService.rejected();
        long floor=trustedFloor(request.recoveryGeneration());
        List<Allocation> previous=jdbc.query("SELECT * FROM agent_epoch_allocations WHERE request_id=?",
                (row,index)->new Allocation(row.getObject("agent_id",java.util.UUID.class),row.getString("gateway_id"),row.getString("connection_id"),row.getString("recovery_generation"),row.getLong("epoch")),request.requestId());
        if (!previous.isEmpty()) return replay(request,previous.getFirst(),floor);
        long epoch=nextEpoch(floor);
        jdbc.update("INSERT INTO agent_epoch_allocations(request_id,agent_id,gateway_id,connection_id,recovery_generation,epoch) VALUES (?,?,?,?,?,?)",
                request.requestId(),request.agentId(),request.gatewayId(),request.connectionId(),request.recoveryGeneration(),epoch);
        replaceConnection(request,epoch);
        return new AgentTypes.Allocated(request.agentId(),epoch,request.recoveryGeneration());
    }

    private long trustedFloor(String generation) {
        var snapshot=recovery.snapshot();
        var high=snapshot.manifest().path("epochHighWaterH");
        if (!snapshot.manifest().path("businessOpen").isBoolean() || !snapshot.manifest().path("businessOpen").booleanValue()
                || !generation.equals(snapshot.current().generation()) || !high.isIntegralNumber() || !high.canConvertToLong()
                || high.longValue()<0 || high.longValue()>=MAX_EPOCH) throw unavailable();
        return high.longValue();
    }

    private long nextEpoch(long floor) {
        Long high=jdbc.queryForObject("SELECT high_water FROM agent_epoch_allocator WHERE singleton_id=1 FOR UPDATE",Long.class);
        if (high==null || high<floor || high>=MAX_EPOCH) throw unavailable();
        long epoch=high+1;
        jdbc.update("UPDATE agent_epoch_allocator SET high_water=? WHERE singleton_id=1",epoch);
        return epoch;
    }

    private AgentTypes.Allocated replay(AgentTypes.Allocation request,Allocation previous,long floor) {
        Long current=jdbc.queryForObject("SELECT connection_epoch FROM agents WHERE id=?",Long.class,request.agentId());
        if (!previous.matches(request) || previous.epoch()<=floor || current==null || current!=previous.epoch()) throw conflict();
        return new AgentTypes.Allocated(request.agentId(),previous.epoch(),request.recoveryGeneration());
    }

    private void replaceConnection(AgentTypes.Allocation request,long epoch) {
        String oldStatus=jdbc.queryForObject("SELECT status FROM agents WHERE id=?",String.class,request.agentId());
        jdbc.update("""
                UPDATE agents SET connection_epoch=?,gateway_id=?,connection_id=?,connection_credential_version=credential_version,status='OFFLINE',
                    disconnect_reason='CONNECTION_REPLACED',updated_at=clock_timestamp() WHERE id=?
                """,epoch,request.gatewayId(),request.connectionId(),request.agentId());
        audit.event("agent-gateway","agent:connection-replace",request.agentId().toString(),"SUCCESS");
        if ("ONLINE".equals(oldStatus)) {
            jdbc.update("INSERT INTO agent_presence_outbox(id,agent_id,connection_epoch,status,reason,occurred_at) VALUES (?,?,?,'OFFLINE','CONNECTION_REPLACED',clock_timestamp())",
                    java.util.UUID.randomUUID(),request.agentId(),epoch);
            audit.event("agent-gateway","agent:offline",request.agentId().toString(),"SUCCESS");
        }
    }

    private record Allocation(java.util.UUID agentId,String gatewayId,String connectionId,String generation,long epoch) {
        boolean matches(AgentTypes.Allocation request) {
            return agentId.equals(request.agentId()) && gatewayId.equals(request.gatewayId())
                    && connectionId.equals(request.connectionId()) && generation.equals(request.recoveryGeneration());
        }
    }
    private static ApiException conflict() { return new ApiException("AGENT_EPOCH_CONFLICT","连接分配请求已失效或冲突",HttpStatus.CONFLICT); }
    private static ApiException unavailable() { return new ApiException("AGENT_EPOCH_UNAVAILABLE","连接代际分配暂时不可用",HttpStatus.SERVICE_UNAVAILABLE); }
}
