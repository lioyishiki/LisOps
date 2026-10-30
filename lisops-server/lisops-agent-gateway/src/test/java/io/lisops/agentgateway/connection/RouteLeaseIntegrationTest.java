package io.lisops.agentgateway.connection;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.integration.DependencyProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/** 使用真实 Redis 验证双网关路由竞争、整数精度及依赖故障下的拒绝行为。 */
class RouteLeaseIntegrationTest {
    /**
     * 并发竞争一百轮，验证旧续租和旧关闭均不能改变较新路由。
     *
     * @throws Exception 并发路由任务等待或临时测试端口准备失败
     */
    @Test void twoGatewayCompetitionAndOldHeartbeatCloseCannotChangeNewEpoch() throws Exception {
        String environment = "agent-route-" + UUID.randomUUID().toString().replace("-", "");
        String agentId = "9007199254740993";
        var first = repository(environment, port()); var second = repository(environment, port());
        var cleanup = cleanup(environment);
        try (var competitors = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 1; round <= 100; round++) {
                AgentRoute older = route(agentId, "gateway-a", (round - 1L) * 2 + 1);
                AgentRoute newer = route(agentId, "gateway-b", (round - 1L) * 2 + 2);
                var applied = competitors.invokeAll(java.util.List.<Callable<Boolean>>of(
                        () -> first.register(older), () -> second.register(newer)));
                assertTrue(applied.get(1).get());
                assertEquals(newer.epoch(), first.current(agentId).epoch());
                assertFalse(first.renew(older.renewed(Instant.now())));
                assertFalse(first.release(older));
                assertTrue(second.renew(newer.renewed(Instant.now())));
            }
            AgentRoute current = second.current(agentId);
            assertEquals("200", current.epoch());
            assertTrue(second.release(current)); assertNull(first.current(agentId));
        } finally { assertAll(() -> cleanup.delete("lisops:" + environment + ":agent-route:" + agentId)); }
    }

    /** 验证最大安全整数附近代次精确比较，路由删除后旧心跳不能重建。 */
    @Test void decimalEpochComparisonDoesNotRoundAndDeletedRedisStateCannotBeRebuiltByOldHeartbeat() {
        String environment = "agent-route-" + UUID.randomUUID().toString().replace("-", "");
        String agentId = "9007199254740993";
        var routes = repository(environment, port()); var cleanup = cleanup(environment);
        try {
            AgentRoute beforeMaximum = route(agentId, "gateway-a", 9007199254740990L);
            AgentRoute maximum = route(agentId, "gateway-b", 9007199254740991L);
            assertTrue(routes.register(beforeMaximum)); assertTrue(routes.register(maximum));
            assertFalse(routes.register(beforeMaximum)); assertFalse(routes.release(beforeMaximum));
            assertEquals("9007199254740991", routes.current(agentId).epoch());
            cleanup.delete("lisops:" + environment + ":agent-route:" + agentId);
            assertFalse(routes.renew(maximum.renewed(Instant.now()))); assertNull(routes.current(agentId));
        } finally { assertAll(() -> cleanup.delete("lisops:" + environment + ":agent-route:" + agentId)); }
    }

    /**
     * 验证 Redis 无法连接时明确拒绝，不使用本地路由绕过共享状态。
     *
     * @throws Exception 并发路由任务等待或临时测试端口准备失败
     */
    @Test void redisOutageFailsClosedWithoutLocalRouteFallback() throws Exception {
        String environment = "agent-route-" + UUID.randomUUID().toString().replace("-", "");
        int unused;
        try (var reserved = new ServerSocket(0)) { unused = reserved.getLocalPort(); }
        var disconnected = repository(environment, unused);
        try {
            var failure = assertThrows(ApiException.class, () -> disconnected.register(route("9007199254740993", "gateway-a", 1)));
            assertEquals("AGENT_ROUTE_UNAVAILABLE", failure.code());
        } finally { closeTestConnections(); }
    }

    /**
     * 创建指定探针、网关和代次的三十秒租约夹具。
     *
     * @param agentId 当前探针的协议标识
     * @param gatewayId 持有连接的网关实例标识
     * @param epoch 本轮竞争需要写入的正整数连接代次
     * @return 使用指定代次、随机连接标识及三十秒到期时间的租约夹具
     */
    private static AgentRoute route(String agentId, String gatewayId, long epoch) {
        return new AgentRoute(agentId, gatewayId, UUID.randomUUID().toString(), Long.toString(epoch),
                Instant.now().plusSeconds(30).toString(), "A".repeat(43));
    }
    /**
     * 按独立测试环境创建真实 Redis 路由仓库。
     *
     * @param environment 项目运行环境标识，用于隔离服务注册和 Redis 键空间
     * @param port 目标 TCP 端口，应在 1 到 65535 之间
     * @return 连接真实 Redis 且只访问指定独立环境的路由仓库
     */
    private static RouteLeaseRepository repository(String environment, int port) {
        return new RouteLeaseRepository(runtime(environment), testRedisTemplate(dependencies(port)), new ObjectMapper());
    }
    /**
     * 创建仅用于清理本测试环境路由键的认证 Redis 客户端。
     *
     * @param environment 项目运行环境标识，用于隔离服务注册和 Redis 键空间
     * @return 仅用于删除本例环境路由键的认证 Redis 客户端
     */
    private static StringRedisTemplate cleanup(String environment) { return testRedisTemplate(dependencies(port())); }
    /**
     * 构造测试网关身份及独立环境配置。
     *
     * @param environment 项目运行环境标识，用于隔离服务注册和 Redis 键空间
     * @return 当前测试网关角色及独立环境的运行配置
     */
    private static RuntimeProperties runtime(String environment) { return new RuntimeProperties("agent-gateway", "test", environment, null, null, null); }
    /**
     * 从必须提供的环境变量构造真实 Redis 测试连接配置。
     *
     * @param port 目标 TCP 端口，应在 1 到 65535 之间
     * @return 从必需外部变量读取的真实 Redis 测试配置
     * @throws IllegalStateException 真实 Redis 集成所需主机或密码未通过环境注入
     */
    private static DependencyProperties dependencies(int port) {
        String hostname = System.getenv("LISOPS_TEST_REDIS_HOST"), password = System.getenv("LISOPS_TEST_REDIS_PASSWORD");
        if (hostname == null || password == null) throw new IllegalStateException("Real Redis test configuration required");
        return new DependencyProperties(null, new DependencyProperties.Redis(hostname, port, password, Duration.ofMillis(300)), null, null, null, null);
    }
    /**
     * 读取外部注入的真实 Redis 测试端口。
     *
     * @return 外部提供的真实 Redis 测试 TCP 端口
     */
    private static int port() { return Integer.parseInt(System.getenv("LISOPS_TEST_REDIS_PORT")); }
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
