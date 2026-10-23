package io.lisops.foundation.integration;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("lisops.dependencies")
public record DependencyProperties(Nacos nacos, Redis redis, Broker broker, Store store,
                                   Metrics metrics, String diagnosticToken) {
    public record Nacos(String host, int port, String username, String password) {}
    public record Redis(String host, int port, String password, Duration timeout) {}
    public record Broker(String host, int port, String username, String password,
                         String vhost, Duration timeout) {}
    public record Store(URI endpoint, String accessKey, String secretKey, Duration timeout) {}
    public record Metrics(URI endpoint, Duration timeout) {}

    public void validate() {
        require(nacos != null && redis != null && broker != null && store != null && metrics != null,
                "lisops.dependencies required");
        endpoint(nacos.host(), nacos.port());
        endpoint(redis.host(), redis.port());
        endpoint(broker.host(), broker.port());
        secret(nacos.password(), "nacos.password");
        secret(redis.password(), "redis.password");
        secret(broker.password(), "broker.password");
        require(store.accessKey() != null && store.accessKey().matches("[A-Za-z0-9_-]{3,128}"),
                "lisops.dependencies.store.access-key invalid");
        secret(store.secretKey(), "store.secret-key");
        secret(diagnosticToken, "diagnostic-token");
        duration(redis.timeout()); duration(broker.timeout());
        duration(store.timeout()); duration(metrics.timeout());
        httpEndpoint(store.endpoint()); httpEndpoint(metrics.endpoint());
    }

    private static void secret(String credential, String field) {
        require(credential != null && credential.length() >= 16
                && !credential.toLowerCase().contains("change")
                && !credential.startsWith("<"), "lisops.dependencies." + field + " requires a secret reference");
    }

    private static void endpoint(String hostname, int port) {
        require(hostname != null && hostname.matches("[a-zA-Z0-9.-]{1,253}")
                && port > 0 && port < 65536, "lisops.dependencies host/port invalid");
    }

    private static void duration(Duration timeout) {
        require(timeout != null && timeout.toMillis() >= 100 && timeout.toMillis() <= 5000,
                "lisops.dependencies.timeout must be 100ms..5s");
    }

    private static void httpEndpoint(URI endpoint) {
        require(endpoint != null && endpoint.getHost() != null && endpoint.getUserInfo() == null
                && endpoint.getQuery() == null && endpoint.getFragment() == null
                && ("http".equals(endpoint.getScheme()) || "https".equals(endpoint.getScheme())),
                "lisops.dependencies.endpoint must be an HTTP origin without credentials");
    }

    private static void require(boolean valid, String constraint) {
        if (!valid) throw new IllegalArgumentException(constraint);
    }

    @Override public String toString() { return "DependencyProperties[credentials=REDACTED]"; }
}
