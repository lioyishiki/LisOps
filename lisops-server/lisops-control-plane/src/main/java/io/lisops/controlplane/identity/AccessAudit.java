package io.lisops.controlplane.identity;

import io.lisops.controlplane.audit.AuditWriter;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class AccessAudit {
    private final AuditWriter audit;
    public AccessAudit(AuditWriter audit) { this.audit = audit; }
    public void denied(UUID userId, String action, String target) {
        String safeAction = IdentityActions.ALL.contains(action) || "host:access".equals(action) ? action : "action:undeclared";
        audit.denied(userId.toString(), safeAction, target, "DENIED");
    }
}
