package io.lisops.foundation.security;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("lisops.security")
public record BrowserSecurityProperties(List<String> allowedOrigins, boolean localLoopbackHttp,
                                        String serviceToken, Path recoveryDirectory,
                                        String recoveryPublicKey, String recoveryKeyId) {
    public void validate() {
        if (allowedOrigins == null || allowedOrigins.isEmpty()) invalid();
        for (String origin : allowedOrigins) validateOrigin(origin);
        if (serviceToken == null || serviceToken.length() < 32 || serviceToken.length() > 256
                || serviceToken.startsWith("<") || serviceToken.toLowerCase(java.util.Locale.ROOT).contains("change")
                || serviceToken.toUpperCase(java.util.Locale.ROOT).contains("SYNTHETIC")) invalid();
        if (recoveryDirectory == null || !recoveryDirectory.isAbsolute()
                || recoveryPublicKey == null || recoveryPublicKey.isBlank()
                || recoveryKeyId == null || !recoveryKeyId.matches("[A-Za-z0-9_.-]{1,64}")) invalid();
    }

    private void validateOrigin(String origin) {
        URI parsed = URI.create(origin);
        String hostname = parsed.getHost();
        boolean loopback = hostname != null && List.of("localhost", "127.0.0.1", "[::1]").contains(hostname);
        if (parsed.getHost() == null || parsed.getUserInfo() != null || parsed.getQuery() != null
                || parsed.getFragment() != null || (parsed.getPath() != null && !parsed.getPath().isEmpty())
                || localLoopbackHttp && !loopback
                || !("https".equals(parsed.getScheme()) || localLoopbackHttp && loopback && "http".equals(parsed.getScheme()))) invalid();
    }

    public String sessionCookie() { return localLoopbackHttp ? "lisops_local_session" : "__Host-lisops_session"; }
    public String nonceCookie() { return localLoopbackHttp ? "lisops_local_prelogin" : "__Host-lisops_prelogin"; }
    public boolean secureCookie() { return !localLoopbackHttp; }
    @Override public String toString() { return "BrowserSecurityProperties[secrets=REDACTED]"; }
    private static void invalid() { throw new IllegalArgumentException("lisops.security requires trusted recovery and precise secure browser configuration"); }
}
