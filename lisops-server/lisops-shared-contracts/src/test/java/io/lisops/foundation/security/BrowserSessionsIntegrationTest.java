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

/** 通过真实 Redis 验证跨实例登出、会话期限和依赖故障拒绝行为。 */
class BrowserSessionsIntegrationTest {
    /** 验证独立客户端共享身份和登出，且空闲续期不能突破八小时绝对期限。 */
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

    /** 验证 Redis 不可用时不能依赖本地状态继续接受已有会话。 */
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

    /** 组装指定 Redis 与可调时钟的会话组件，隔离全局 Sa-Token DAO。 */
    private static BrowserSessions sessions(SecurityRedis redis, Clock clock) {
        SaTokenDao dao = new SaTokenRedisDao(redis, new ObjectMapper());
        StpLogic logic = new StpLogic("lisops") { /** 为匿名登录逻辑显式返回该测试独立 DAO，避免全局状态干扰。 */ @Override public SaTokenDao getSaTokenDao() { return dao; } };
        logic.setConfig(new SaTokenConfig().setTimeout(28800).setActiveTimeout(-1).setIsLog(false).setIsPrint(false));
        var factory = new StaticListableBeanFactory(); factory.addBean("clock", clock);
        return new BrowserSessions(redis, logic, new BrowserSecurityProperties(List.of("https://console.example.test"),
                false, "x".repeat(32), Path.of("."), "key", "key-id"), factory.getBeanProvider(Clock.class));
    }
    /** 按独立环境创建真实 Redis 客户端，缺少必要配置时直接失败。 */
    private static SecurityRedis redis(String environment, int port) {
        String host = System.getenv("LISOPS_TEST_REDIS_HOST");
        String password = System.getenv("LISOPS_TEST_REDIS_PASSWORD");
        if (host == null || password == null) throw new IllegalStateException("Real Redis test configuration required");
        var settings = new DependencyProperties.Redis(host, port, password, Duration.ofMillis(300));
        return new SecurityRedis(new RuntimeProperties("control-plane", "test", environment, null, null, null),
                new DependencyProperties(null, settings, null, null, null, null));
    }
    /** 读取外部提供的 Redis 测试端口。 */
    private static int redisPort() { return Integer.parseInt(System.getenv("LISOPS_TEST_REDIS_PORT")); }

    /** 可跨时区视图共享时间进度的测试时钟，用于精确覆盖会话期限边界。 */
    private static final class AdjustableClock extends Clock {
        private final AtomicReference<Instant> instant;
        private final ZoneId zone;
        /** 绑定合成时间和时区，默认以 UTC 视图开始。 */
        AdjustableClock(Instant instant) { this(new AtomicReference<>(instant), ZoneOffset.UTC); }
        /** 绑定合成时间和时区，默认以 UTC 视图开始。 */
        private AdjustableClock(AtomicReference<Instant> instant, ZoneId zone) { this.instant = instant; this.zone = zone; }
        /** 原子推进合成时间，避免测试依赖真实等待。 */
        void advance(Duration elapsed) { instant.updateAndGet(previous -> previous.plus(elapsed)); }
        /** 返回当前时钟视图配置的时区。 */
        @Override public ZoneId getZone() { return zone; }
        /** 创建共享同一时间进度的另一个时区视图。 */
        @Override public Clock withZone(ZoneId zone) { return new AdjustableClock(instant, zone); }
        /** 返回当前原子时间值，供被测会话进行期限判断。 */
        @Override public Instant instant() { return instant.get(); }
    }
}
