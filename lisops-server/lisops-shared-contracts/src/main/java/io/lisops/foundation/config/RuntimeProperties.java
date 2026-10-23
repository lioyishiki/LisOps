package io.lisops.foundation.config;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

// Configuration records group one boundary's settings; revisit when independent callers split it.
@ConfigurationProperties("lisops")
public record RuntimeProperties(String role, String instanceId, String environment,
                                Http http, Database database, Ai ai) {
    public record Http(String host, int port) {}
    public record Ai(URI target, Duration deadline) {}
    public record Database(boolean enabled, boolean migrate, String url, String username,
                           String password, String migrationUsername, String migrationPassword,
                           String schema, int maximumPoolSize, Duration connectionTimeout,
                           Duration migrationLockTimeout) {
        @Override public String toString() {
            return "Database[enabled=" + enabled + ", migrate=" + migrate + ", credentials=redacted]";
        }
    }
}
