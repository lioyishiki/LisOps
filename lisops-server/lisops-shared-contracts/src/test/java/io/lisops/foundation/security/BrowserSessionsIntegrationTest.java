package io.lisops.foundation.security;

import static org.junit.jupiter.api.Assertions.*;
import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.dao.SaTokenDao;
import cn.dev33.satoken.stp.StpLogic;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.integration.DependencyProperties;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class BrowserSessionsIntegrationTest {
    @Test void independentClientsShareLogoutAndEnforceIdleAndAbsoluteExpiry() {
        String environment = "session-" + UUID.randomUUID().toString().replace("-", "");
        var clock = new AdjustableClock(Instant.parse("2030-01-01T00:00:00Z"));
        var first = redis(environment, redisPort());
        var second = redis(environment, redisPort());
        try {
            var sessionsA = sessions(first, clock);
            var sessionsB = sessions(second, clock);
            UUID userId = UUID.randomUUID();
            var issued = sessionsA.issue(userId, SecuritySecrets.randomToken(), 7);
            assertEquals(userId, sessionsB.subject(issued.token()).userId());
            assertEquals(issued.csrfToken(), sessionsB.csrfToken(issued.token()));
            long ttl = second.ttl("session:" + SecuritySecrets.sha256(issued.token()));
            assertTrue(ttl > 1790 && ttl <= 1800);
            sessionsB.revoke(issued.token());
            assertEquals(401, assertThrows(ApiException.class, () -> sessionsA.subject(issued.token())).status().value());
            var idle = sessionsA.issue(userId, SecuritySecrets.randomToken(), 7);
            clock.advance(Duration.ofMinutes(30));
            assertEquals(401, assertThrows(ApiException.class, () -> sessionsB.subject(idle.token())).status().value());
            var absolute = sessionsA.issue(userId, SecuritySecrets.randomToken(), 7);
            for (int interval = 0; interval < 16; interval++) { clock.advance(Duration.ofSeconds(1700)); sessionsB.subject(absolute.token()); }
            assertTrue(second.ttl("session:" + SecuritySecrets.sha256(absolute.token())) <= 1600);
            clock.advance(Duration.ofSeconds(1600));
            assertEquals(401, assertThrows(ApiException.class, () -> sessionsA.subject(absolute.token())).status().value());
        } finally { assertAll(() -> RedisTestNamespace.remove(environment), first::close, second::close); }
    }

    @Test void unavailableRedisCannotReuseAnExistingSessionFromLocalState() throws Exception {
        String environment = "session-" + UUID.randomUUID().toString().replace("-", "");
        var clock = new AdjustableClock(Instant.parse("2030-01-01T00:00:00Z"));
        var connected = redis(environment, redisPort());
        int unavailablePort;
        try (var reserve = new ServerSocket(0)) { unavailablePort = reserve.getLocalPort(); }
        var disconnected = redis(environment, unavailablePort);
        try {
            var active = sessions(connected, clock).issue(UUID.randomUUID(), SecuritySecrets.randomToken(), 0);
            var rejected = assertThrows(ApiException.class, () -> sessions(disconnected, clock).subject(active.token()));
            assertEquals("AUTH_UNAVAILABLE", rejected.code());
            assertEquals(503, rejected.status().value());
            sessions(connected, clock).revoke(active.token());
        } finally { assertAll(() -> RedisTestNamespace.remove(environment), connected::close, disconnected::close); }
    }

    private static BrowserSessions sessions(SecurityRedis redis, Clock clock) {
        SaTokenDao dao = new SaTokenRedisDao(redis, new ObjectMapper());
        StpLogic logic = new StpLogic("lisops") { @Override public SaTokenDao getSaTokenDao() { return dao; } };
        logic.setConfig(new SaTokenConfig().setTimeout(28800).setActiveTimeout(-1).setIsLog(false).setIsPrint(false));
        var factory = new StaticListableBeanFactory(); factory.addBean("clock", clock);
        return new BrowserSessions(redis, logic, new BrowserSecurityProperties(List.of("https://console.example.test"),
                false, "x".repeat(32), Path.of("."), "key", "key-id"), factory.getBeanProvider(Clock.class));
    }
    private static SecurityRedis redis(String environment, int port) {
        String host = System.getenv("LISOPS_TEST_REDIS_HOST");
        String password = System.getenv("LISOPS_TEST_REDIS_PASSWORD");
        if (host == null || password == null) throw new IllegalStateException("Real Redis test configuration required");
        var settings = new DependencyProperties.Redis(host, port, password, Duration.ofMillis(300));
        return new SecurityRedis(new RuntimeProperties("control-plane", "test", environment, null, null, null),
                new DependencyProperties(null, settings, null, null, null, null));
    }
    private static int redisPort() { return Integer.parseInt(System.getenv("LISOPS_TEST_REDIS_PORT")); }

    private static final class AdjustableClock extends Clock {
        private final AtomicReference<Instant> instant;
        private final ZoneId zone;
        AdjustableClock(Instant instant) { this(new AtomicReference<>(instant), ZoneOffset.UTC); }
        private AdjustableClock(AtomicReference<Instant> instant, ZoneId zone) { this.instant = instant; this.zone = zone; }
        void advance(Duration elapsed) { instant.updateAndGet(previous -> previous.plus(elapsed)); }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId zone) { return new AdjustableClock(instant, zone); }
        @Override public Instant instant() { return instant.get(); }
    }
}
