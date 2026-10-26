package io.lisops.controlplane.agents;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.registration.RegistrationCredentialConsumer;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecuritySecrets;
import io.lisops.foundation.security.TrustedRecovery;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentCredentialService {
    private static final Set<String> POLICY = Set.of("BASIC_INFO","HEARTBEAT");
    private final AgentRepository agents;
    private final RegistrationCredentialConsumer bootstrap;
    private final TrustedRecovery recovery;
    private final AuditWriter audit;

    public AgentCredentialService(AgentRepository agents, RegistrationCredentialConsumer bootstrap, TrustedRecovery recovery, AuditWriter audit) {
        this.agents=agents; this.bootstrap=bootstrap; this.recovery=recovery; this.audit=audit;
    }

    @Transactional
    public AgentTypes.Identity register(AgentTypes.Registration request) {
        AgentText.requireBounded(request.name(),128);
        var binding=bootstrap.consume(request.hostId(),request.bootstrapToken());
        UUID id=UUID.randomUUID();
        String secret=SecuritySecrets.randomToken();
        var created=new AgentRepository.NewAgent(id,binding.id(),request,SecuritySecrets.sha256(secret),binding.recoveryGeneration(),effective(request.capabilities()));
        agents.insert(created);
        audit.event("agent-bootstrap","agent:register",id.toString(),"SUCCESS");
        return identity(id,binding.recoveryGeneration(),secret);
    }

    @Transactional
    public AgentTypes.Authenticated authenticate(AgentTypes.Authentication request) {
        String generation=recovery.current().generation();
        var secret=agents.secret(request.agentId());
        String[] parts=request.credential().split("\\.",-1);
        if (parts.length!=4 || !parts[0].equals("lisagent1") || !parts[1].matches("[A-Za-z0-9_-]{43}")
                || !parts[2].equals(request.agentId().toString()) || !parts[3].matches("[A-Za-z0-9_-]{43}")) throw rejected();
        if (secret.agent().revokedAt()!=null || !SecuritySecrets.equal(generation,secret.generation())
                || !SecuritySecrets.equal(generation,parts[1]) || !SecuritySecrets.equal(secret.digest(),SecuritySecrets.sha256(parts[3]))) throw rejected();
        var agent=secret.agent();
        return new AgentTypes.Authenticated(agent.id(),agent.hostId(),generation,agent.platform(),agent.capabilities(),secret.credentialVersion());
    }

    static List<String> effective(List<String> declared) { return declared.stream().filter(POLICY::contains).distinct().sorted().toList(); }
    static AgentTypes.Identity identity(UUID id,String generation,String secret) {
        return new AgentTypes.Identity(id,"lisagent1."+generation+"."+id+"."+secret,generation);
    }
    static ApiException rejected() { return new ApiException("AGENT_IDENTITY_REJECTED","探针身份无效",HttpStatus.UNAUTHORIZED); }
}
