package io.lisops.controlplane.identity;

import io.lisops.controlplane.identity.integration.LoginRateLimiter;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.security.SecurityRedis;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 通过独立 Redis 命名空间验证双维度限流的并发原子性。 */
class LoginRateLimiterIntegrationTest {
    /**
     * 用十个并发请求验证账户和来源各最多接受五次失败，并清理独立 Redis 命名空间。
     *
     * @throws IllegalStateException 真实 Redis 用例所需的地址或密码未配置
     * @throws Exception 并发登录限流测试任务的调度、等待或结果获取失败
     */
    @Test void atomicAccountAndSourceReservationsCapConcurrentFailuresAtFive() throws Exception {
        String host = System.getenv("LISOPS_TEST_REDIS_HOST");
        String password = System.getenv("LISOPS_TEST_REDIS_PASSWORD");
        int port = Integer.parseInt(System.getenv("LISOPS_TEST_REDIS_PORT"));
        if (host == null || password == null) throw new IllegalStateException("Real Redis test configuration required");
        var settings = new DependencyProperties.Redis(host, port, password, Duration.ofMillis(300));
        String environment = "limit-" + UUID.randomUUID().toString().replace("-", "");
        var runtime = new RuntimeProperties("control-plane", "test", environment, null, null, null);
        var redis = new SecurityRedis(runtime, testRedisTemplate(new DependencyProperties(null, settings, null, null, null, null)));
        try (var executor = Executors.newFixedThreadPool(10)) {
            var limiter = new LoginRateLimiter(redis);
            var start = new CountDownLatch(1);
            var accepted = new AtomicInteger();
            var rejected = new AtomicInteger();
            var tasks = java.util.stream.IntStream.range(0, 10).mapToObj(index -> executor.submit(() -> {
                start.await();
                try { limiter.failed(limiter.reserve("synthetic-account", "synthetic-source")); accepted.incrementAndGet(); }
                catch (ApiException limit) { assertEquals(429, limit.status().value()); rejected.incrementAndGet(); }
                return null;
            })).toList();
            start.countDown();
            for (var task : tasks) task.get();
            assertEquals(5, accepted.get()); assertEquals(5, rejected.get());
            assertEquals("AUTH_RATE_LIMITED", assertThrows(ApiException.class,
                    () -> limiter.reserve("synthetic-account", "different-source")).code());
            assertEquals("AUTH_RATE_LIMITED", assertThrows(ApiException.class,
                    () -> limiter.reserve("different-account", "synthetic-source")).code());
        } finally { assertAll(() -> RedisTestNamespace.remove(environment)); }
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
        testRedisContexts.forEach(org.springframework.context.annotation.AnnotationConfigApplicationContext::close);
        testRedisContexts.clear();
    }

}
