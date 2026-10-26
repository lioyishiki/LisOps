package io.lisops.controlplane.agents;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecuritySecrets;
import java.time.Clock;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentManagementService {
    private final AgentRepository agents;
    private final AgentPresenceService presence;
    private final SecurityAccess access;
    private final AuditWriter audit;
    private final Clock clock;
    // Host authorization and audit must accompany every identity mutation; revisit if the use cases are separated.
    public AgentManagementService(AgentRepository agents,AgentPresenceService presence,SecurityAccess access,AuditWriter audit,Clock clock) {
        this.agents=agents; this.presence=presence; this.access=access; this.audit=audit; this.clock=clock;
    }
    @Transactional
    public AgentTypes.Page page(AgentRepository.Filter filter) {
        access.requireAction("host:read"); presence.reconcile();
        return agents.page(filter,access.visibleHostIds());
    }
    @Transactional
    public AgentTypes.Agent find(UUID id) {
        access.requireAction("host:read");
        var agent=agents.find(id); access.requireHost(agent.hostId()); presence.reconcile();
        return agents.find(id);
    }
    @Transactional
    public AgentTypes.Agent rename(UUID id,AgentTypes.Rename request) {
        access.requireAction("host:write"); requireHost(id);
        AgentText.requireBounded(request.name(),128);
        agents.rename(id,request.name());
        audit.event(actor(),"agent:rename",id.toString(),"SUCCESS");
        return agents.find(id);
    }
    @Transactional
    public AgentTypes.Identity rotate(UUID id) {
        access.requireAction("credential:issue"); requireHost(id);
        var identity=agents.secret(id);
        if (identity.agent().revokedAt()!=null || !identity.generation().equals(access.current().recoveryGeneration())) throw revoked();
        String secret=SecuritySecrets.randomToken(); agents.rotate(id,SecuritySecrets.sha256(secret));
        presence.identityChanged(identity,"OFFLINE","CREDENTIAL_ROTATED",clock.instant());
        audit.event(actor(),"agent:credential-rotate",id.toString(),"SUCCESS");
        return AgentCredentialService.identity(id,identity.generation(),secret);
    }
    @Transactional
    public AgentTypes.Agent revoke(UUID id) {
        access.requireAction("credential:revoke"); requireHost(id);
        var identity=agents.secret(id);
        if (identity.agent().revokedAt()==null) {
            agents.revoke(id,clock.instant());
            presence.identityChanged(identity,"REVOKED","CREDENTIAL_REVOKED",clock.instant());
            audit.event(actor(),"agent:credential-revoke",id.toString(),"SUCCESS");
        }
        return agents.find(id);
    }
    private void requireHost(UUID id) { access.requireHost(agents.find(id).hostId()); }
    private String actor() { return access.current().userId().toString(); }
    private static ApiException revoked() { return new ApiException("AGENT_REVOKED","探针身份已失效，需要重新注册",HttpStatus.CONFLICT); }
}
