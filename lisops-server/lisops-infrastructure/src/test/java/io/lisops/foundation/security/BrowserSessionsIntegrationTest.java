package io.lisops.foundation.security;

import static org.junit.jupiter.api.Assertions.*;
import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.dao.SaTokenDao;
import cn.dev33.satoken.stp.StpLogic;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.contracts.EntityId;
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
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** 通过真实 Redis 验证跨实例登出、会话期限和依赖故障拒绝行为。 */
class BrowserSessionsIntegrationTest {
    private SaTokenDao previousDao;
    private java.util.Map<String, StpLogic> previousLogics;

    /** 保存官方会话持久层及登录逻辑，避免真实 Redis 夹具污染其它测试。 */
    @BeforeEach void saveSaTokenGlobals() {
        previousDao = SaManager.getSaTokenDao();
        previousLogics = new java.util.HashMap<>(SaManager.stpLogicMap);
    }

    /** 验证独立客户端共享身份和登出，且空闲续期不能突破八小时绝对期限。 */
    @Test void independentClientsShareLogoutAndEnforceIdleAndAbsoluteExpiry() {
        String environment = "session-" + UUID.randomUUID().toString().replace("-", "");
        var clock = new AdjustableClock(Instant.parse("2030-01-01T00:00:00Z"));
        var first = redis(environment, redisPort());
        var second = redis(environment, redisPort());
        try {
            var sessionsA = sessions(first, clock);
            var sessionsB = sessions(second, clock);
            EntityId userId = new EntityId(9007199254740993L);
            var issued = sessionsA.issue(userId, SecuritySecrets.randomToken(), 7);
            assertEquals(userId, sessionsB.subject(issued.token()).userId());
            assertEquals(issued.csrfToken(), sessionsB.csrfToken(issued.token()));
            long ttl = SaManager.getSaTokenDao().getTimeout(logic().splicingKeyTokenValue(SecuritySecrets.sha256(issued.token())));
            assertTrue(ttl > 28790 && ttl <= 28800);
            sessionsB.revoke(issued.token());
            assertEquals(401, assertThrows(ApiException.class, () -> sessionsA.subject(issued.token())).status().value());
            var idle = sessionsA.issue(userId, SecuritySecrets.randomToken(), 7);
            SaManager.getSaTokenDao().update(logic().splicingKeyLastActiveTime(SecuritySecrets.sha256(idle.token())),
                    Long.toString(System.currentTimeMillis() - Duration.ofMinutes(30).toMillis()));
            assertEquals(401, assertThrows(ApiException.class, () -> sessionsB.subject(idle.token())).status().value());
            var absolute = sessionsA.issue(userId, SecuritySecrets.randomToken(), 7);
            for (int interval = 0; interval < 16; interval++) { clock.advance(Duration.ofSeconds(1700)); sessionsB.subject(absolute.token()); }
            assertTrue(SaManager.getSaTokenDao().getTimeout(logic().splicingKeyTokenValue(SecuritySecrets.sha256(absolute.token()))) <= 28800);
            clock.advance(Duration.ofSeconds(1600));
            assertEquals(401, assertThrows(ApiException.class, () -> sessionsA.subject(absolute.token())).status().value());
        } finally { assertAll(() -> RedisTestNamespace.remove(environment)); }
    }

    /**
     * 验证 Redis 不可用时不能依赖本地状态继续接受已有会话。
     *
     * @throws Exception 用于重现 Redis 不可达的本地端口准备失败
     */
    @Test void unavailableRedisCannotReuseAnExistingSessionFromLocalState() throws Exception {
        String environment = "session-" + UUID.randomUUID().toString().replace("-", "");
        var clock = new AdjustableClock(Instant.parse("2030-01-01T00:00:00Z"));
        var connected = redis(environment, redisPort());
        int unavailablePort;
        try (var reserve = new ServerSocket(0)) { unavailablePort = reserve.getLocalPort(); }
        var disconnected = redis(environment, unavailablePort);
        try {
            var active = sessions(connected, clock).issue(new EntityId(9007199254740993L), SecuritySecrets.randomToken(), 0);
            var rejected = assertThrows(ApiException.class, () -> sessions(disconnected, clock).subject(active.token()));
            assertEquals("AUTH_UNAVAILABLE", rejected.code());
            assertEquals(503, rejected.status().value());
            sessions(connected, clock).revoke(active.token());
        } finally { assertAll(() -> RedisTestNamespace.remove(environment)); }
    }

    /**
     * 组装指定 Redis 与可调时钟的会话组件，隔离全局 Sa-Token DAO。
     *
     * @param redis 共享认证状态的环境隔离 Redis 客户端
     * @param clock 会话期限使用的可替换时钟
     * @return 使用独立 Redis DAO 和指定可调时钟的共享会话组件
     */
    private static BrowserSessions sessions(SecurityRedis redis, Clock clock) {
        SaTokenDao dao = new SaTokenRedisDao(redis, new ObjectMapper());
        SaManager.setSaTokenDao(dao);
        StpLogic logic = new StpLogic("lisops") {
            /**
             * 为匿名登录逻辑显式返回该测试独立 DAO，避免全局状态干扰。
             *
             * @return 当前会话夹具绑定的独立 DAO，不读取全局默认 DAO
             */
            @Override public SaTokenDao getSaTokenDao() { return dao; } };
        logic.setConfig(new SaTokenConfig().setTimeout(28800).setActiveTimeout(1800).setIsShare(false)
                .setAutoRenew(false).setIsLog(false).setIsPrint(false));
        var factory = new StaticListableBeanFactory(); factory.addBean("clock", clock);
        return new BrowserSessions(logic, new BrowserSecurityProperties(List.of("https://console.example.test"),
                false, "x".repeat(32), Path.of("."), "key", "key-id"), factory.getBeanProvider(Clock.class));
    }

    /** @return 当前夹具注册的官方登录逻辑，用于直接控制框架期限记录 */
    private static StpLogic logic() { return SaManager.getStpLogic("lisops"); }
    /**
     * 按独立环境创建真实 Redis 客户端，缺少必要配置时直接失败。
     *
     * @param environment 项目运行环境标识，用于隔离服务注册和 Redis 键空间
     * @param port 目标 TCP 端口，应在 1 到 65535 之间
     * @return 仅访问本例唯一环境命名空间的真实 Redis 客户端
     * @throws IllegalStateException 真实 Redis 主机或密码未通过环境注入
     */
    private static SecurityRedis redis(String environment, int port) {
        String host = System.getenv("LISOPS_TEST_REDIS_HOST");
        String password = System.getenv("LISOPS_TEST_REDIS_PASSWORD");
        if (host == null || password == null) throw new IllegalStateException("Real Redis test configuration required");
        var settings = new DependencyProperties.Redis(host, port, password, Duration.ofMillis(300));
        return new SecurityRedis(new RuntimeProperties("control-plane", "test", environment, null, null, null), testRedisTemplate(new DependencyProperties(null, settings, null, null, null, null)));
    }
    /**
     * 读取外部提供的 Redis 测试端口。
     *
     * @return 外部注入的真实 Redis 测试端口
     */
    private static int redisPort() { return Integer.parseInt(System.getenv("LISOPS_TEST_REDIS_PORT")); }

    /** 可跨时区视图共享时间进度的测试时钟，用于精确覆盖会话期限边界。 */
    private static final class AdjustableClock extends Clock {
        private final AtomicReference<Instant> instant;
        private final ZoneId zone;
        /**
         * 绑定合成时间和时区，默认以 UTC 视图开始。
         *
         * @param instant 用于当前时间边界判断的时间点
         */
        AdjustableClock(Instant instant) { this(new AtomicReference<>(instant), ZoneOffset.UTC); }
        /**
         * 绑定合成时间和时区，默认以 UTC 视图开始。
         *
         * @param instant 可被多个测试时区视图共享的原子时间值
         * @param zone 测试时钟视图的时区，与其它视图共享同一时间进度
         */
        private AdjustableClock(AtomicReference<Instant> instant, ZoneId zone) { this.instant = instant; this.zone = zone; }
        /**
         * 原子推进合成时间，避免测试依赖真实等待。
         *
         * @param elapsed 需要推进测试时钟的合成时间跨度
         */
        void advance(Duration elapsed) { instant.updateAndGet(previous -> previous.plus(elapsed)); }
        /**
         * 返回当前时钟视图配置的时区。
         *
         * @return 当前测试时钟视图的时区
         */
        @Override public ZoneId getZone() { return zone; }
        /**
         * 创建共享同一时间进度的另一个时区视图。
         *
         * @param zone 测试时钟视图的时区，与其它视图共享同一时间进度
         * @return 采用指定时区且共享原子时间进度的新时钟视图
         */
        @Override public Clock withZone(ZoneId zone) { return new AdjustableClock(instant, zone); }
        /**
         * 返回当前原子时间值，供被测会话进行期限判断。
         *
         * @return 当前共享合成时间，不依赖真实系统时钟
         */
        @Override public Instant instant() { return instant.get(); }
    }
    private static final java.util.List<org.springframework.context.annotation.AnnotationConfigApplicationContext> testRedisContexts = new java.util.ArrayList<>();

    /**
     * 由官方自动配置创建隔离 Redis 模板，登记上下文以统一释放其工厂和客户端资源。
     *
     * @param dependencies 外部隔离测试 Redis 的连接与超时配置
     * @return 由本测试上下文管理连接生命周期的官方字符串模板
     */
    private static org.springframework.data.redis.core.StringRedisTemplate testRedisTemplate(DependencyProperties dependencies) {
        var settings = dependencies.redis();
        var redisContext = new org.springframework.context.annotation.AnnotationConfigApplicationContext();
        org.springframework.boot.test.util.TestPropertyValues.of(
                "spring.data.redis.host=" + settings.host(), "spring.data.redis.port=" + settings.port(),
                "spring.data.redis.password=" + settings.password(), "spring.data.redis.timeout=" + settings.timeout(),
                "spring.data.redis.connect-timeout=" + settings.timeout(),
                "spring.data.redis.lettuce.shutdown-timeout=100ms", "spring.data.redis.lettuce.pool.enabled=false")
                .applyTo(redisContext);
        redisContext.register(org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration.class);
        testRedisContexts.add(redisContext);
        redisContext.refresh();
        return redisContext.getBean(org.springframework.data.redis.core.StringRedisTemplate.class);
    }

    /**
     * 关闭本用例的官方 Redis 上下文并清空登记，避免后续测试复用关闭资源。
     */
    @org.junit.jupiter.api.AfterEach void closeTestConnections() {
        try {
            testRedisContexts.forEach(org.springframework.context.annotation.AnnotationConfigApplicationContext::close);
            testRedisContexts.clear();
        } finally {
            SaManager.setSaTokenDao(previousDao);
            SaManager.stpLogicMap.clear();
            SaManager.stpLogicMap.putAll(previousLogics);
        }
    }

}
