package io.lisops.controlplane.identity;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.TrustedRecovery;
import java.time.Clock;
import org.springframework.stereotype.Component;

@Component
public record LoginDependencies(TrustedRecovery recovery, BrowserSessions sessions, AuditWriter audit, Clock clock) {}
