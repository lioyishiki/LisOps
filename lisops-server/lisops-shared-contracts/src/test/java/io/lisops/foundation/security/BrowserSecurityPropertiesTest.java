package io.lisops.foundation.security;

import static org.junit.jupiter.api.Assertions.*;
import io.lisops.foundation.config.RuntimeProperties;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class BrowserSecurityPropertiesTest {
    @Test void browserCredentialsNeverPermitWildcardsOrProductionPlainHttp() {
        assertThrows(IllegalArgumentException.class, () -> properties("*", false).validate());
        assertThrows(IllegalArgumentException.class, () -> properties("http://console.example.test", false).validate());
        assertThrows(IllegalArgumentException.class, () -> properties("https://console.example.test", true).validate());
        assertDoesNotThrow(() -> properties("https://console.example.test", false).validate());
        assertDoesNotThrow(() -> properties("http://127.0.0.1:5173", true).validate());
    }
    @Test void sessionCookiesHaveSeparateProductionAndExplicitLocalNames() {
        assertEquals("__Host-lisops_session", properties("https://console.example.test", false).sessionCookie());
        assertTrue(properties("https://console.example.test", false).secureCookie());
        assertEquals("lisops_local_session", properties("http://localhost:5173", true).sessionCookie());
    }

    @Test void localHttpCannotBindAPublicOrPrivateNetworkListener() {
        for (String host : List.of("0.0.0.0", "::", "example.test")) {
            var runtime = new RuntimeProperties("control-plane", "test", "test", new RuntimeProperties.Http(host, 8080), null, null);
            assertThrows(IllegalArgumentException.class, () -> new SecurityConfiguration(properties("http://localhost:5173", true), runtime));
        }
        for (String host : List.of("127.0.0.1", "localhost", "::1", "[::1]")) {
            var runtime = new RuntimeProperties("control-plane", "test", "test", new RuntimeProperties.Http(host, 8080), null, null);
            assertDoesNotThrow(() -> new SecurityConfiguration(properties("http://localhost:5173", true), runtime));
        }
    }
    private static BrowserSecurityProperties properties(String origin, boolean loopback) {
        return new BrowserSecurityProperties(List.of(origin), loopback, "x".repeat(32),
                Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath(), "key", "key-id");
    }
}
