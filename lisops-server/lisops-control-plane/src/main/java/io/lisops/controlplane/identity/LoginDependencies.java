package io.lisops.controlplane.identity;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.TrustedRecovery;
import java.time.Clock;
import org.springframework.stereotype.Component;

/** 聚合登录流程共同使用的恢复权威、会话、审计和时钟依赖。 */
@Component
public record LoginDependencies(TrustedRecovery recovery, BrowserSessions sessions, AuditWriter audit, Clock clock) {}
