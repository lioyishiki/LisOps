package io.lisops.agentgateway.connection;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.security.SecurityRedis;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class RouteLeaseIntegrationTest {
    @Test void twoGatewayCompetitionAndOldHeartbeatCloseCannotChangeNewEpoch() throws Exception {
        String environment = "agent-route-" + UUID.randomUUID().toString().replace("-", "");
        String agentId = UUID.randomUUID().toString();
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
        } finally { assertAll(() -> cleanup.delete("agent-route:" + agentId), first::close, second::close, cleanup::close); }
    }

    @Test void decimalEpochComparisonDoesNotRoundAndDeletedRedisStateCannotBeRebuiltByOldHeartbeat() {
        String environment = "agent-route-" + UUID.randomUUID().toString().replace("-", "");
        String agentId = UUID.randomUUID().toString();
        var routes = repository(environment, port()); var cleanup = cleanup(environment);
        try {
            AgentRoute beforeMaximum = route(agentId, "gateway-a", 9007199254740990L);
            AgentRoute maximum = route(agentId, "gateway-b", 9007199254740991L);
            assertTrue(routes.register(beforeMaximum)); assertTrue(routes.register(maximum));
            assertFalse(routes.register(beforeMaximum)); assertFalse(routes.release(beforeMaximum));
            assertEquals("9007199254740991", routes.current(agentId).epoch());
            cleanup.delete("agent-route:" + agentId);
            assertFalse(routes.renew(maximum.renewed(Instant.now()))); assertNull(routes.current(agentId));
        } finally { assertAll(() -> cleanup.delete("agent-route:" + agentId), routes::close, cleanup::close); }
    }

    @Test void redisOutageFailsClosedWithoutLocalRouteFallback() throws Exception {
        String environment = "agent-route-" + UUID.randomUUID().toString().replace("-", "");
        int unused;
        try (var reserved = new ServerSocket(0)) { unused = reserved.getLocalPort(); }
        var disconnected = repository(environment, unused);
        try {
            var failure = assertThrows(ApiException.class, () -> disconnected.register(route(UUID.randomUUID().toString(), "gateway-a", 1)));
            assertEquals("AGENT_ROUTE_UNAVAILABLE", failure.code());
        } finally { disconnected.close(); }
    }

    private static AgentRoute route(String agentId, String gatewayId, long epoch) {
        return new AgentRoute(agentId, gatewayId, UUID.randomUUID().toString(), Long.toString(epoch),
                Instant.now().plusSeconds(30).toString(), "A".repeat(43));
    }
    private static RouteLeaseRepository repository(String environment, int port) {
        return new RouteLeaseRepository(runtime(environment), dependencies(port), new ObjectMapper());
    }
    private static SecurityRedis cleanup(String environment) { return new SecurityRedis(runtime(environment), dependencies(port())); }
    private static RuntimeProperties runtime(String environment) { return new RuntimeProperties("agent-gateway", "test", environment, null, null, null); }
    private static DependencyProperties dependencies(int port) {
        String hostname = System.getenv("LISOPS_TEST_REDIS_HOST"), password = System.getenv("LISOPS_TEST_REDIS_PASSWORD");
        if (hostname == null || password == null) throw new IllegalStateException("Real Redis test configuration required");
        return new DependencyProperties(null, new DependencyProperties.Redis(hostname, port, password, Duration.ofMillis(300)), null, null, null, null);
    }
    private static int port() { return Integer.parseInt(System.getenv("LISOPS_TEST_REDIS_PORT")); }
}
