package io.lisops.controlplane.registration;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.foundation.security.SecuritySecrets;
import io.lisops.foundation.security.TrustedRecovery;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RegistrationCredentialConsumer {
    private final RegistrationCredentialRepository credentials;
    private final TrustedRecovery recovery;
    private final AuditWriter audit;

    public RegistrationCredentialConsumer(RegistrationCredentialRepository credentials, TrustedRecovery recovery, AuditWriter audit) {
        this.credentials = credentials;
        this.recovery = recovery;
        this.audit = audit;
    }

    @Transactional
    public Binding consume(UUID hostId, String submittedCredential) {
        String generation = recovery.current().generation();
        var parsed = RegistrationCredentialParser.parse(submittedCredential);
        if (!SecuritySecrets.equal(generation, parsed.recoveryGeneration())) throw RegistrationCredentialParser.invalid();
        credentials.lockRegistrationHost(hostId);
        String submittedDigest = SecuritySecrets.sha256(parsed.secret());
        if (!SecuritySecrets.equal(credentials.digest(parsed.id(), hostId), submittedDigest)) throw RegistrationCredentialParser.invalid();
        var consumption = new RegistrationCredentialRepository.Consumption(parsed.id(), hostId, generation, submittedDigest);
        if (!credentials.consume(consumption)) throw RegistrationCredentialParser.invalid();
        UUID bindingId = credentials.bind(parsed.id(), hostId, generation);
        audit.event("agent-bootstrap", "credential:consume", parsed.id().toString(), "SUCCESS");
        return new Binding(bindingId, hostId, generation);
    }

    public record Binding(UUID id, UUID hostId, String recoveryGeneration) {}
}
