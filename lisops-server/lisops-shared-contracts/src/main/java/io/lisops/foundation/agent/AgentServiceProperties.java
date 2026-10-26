package io.lisops.foundation.agent;

import java.net.URI;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("lisops.agent")
public record AgentServiceProperties(String serviceToken, boolean internalHttpLoopback) {
    public void validate() {
        if (serviceToken == null || !serviceToken.matches("[A-Za-z0-9_-]{32,256}")) {
            throw new IllegalArgumentException("Agent internal service identity is required");
        }
    }

    public URI internalEndpoint(String host, int port, String path) {
        boolean loopback = Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(host);
        if (internalHttpLoopback && !loopback) throw new IllegalArgumentException("Internal HTTP requires loopback");
        String literal = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return URI.create((internalHttpLoopback ? "http" : "https") + "://" + literal + ":" + port + path);
    }

    @Override public String toString() { return "AgentServiceProperties[serviceToken=REDACTED]"; }
}
