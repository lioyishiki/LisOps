package io.lisops.foundation.remote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.config.RuntimeProperties;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import io.lisops.foundation.autoconfigure.PlatformAutoConfiguration;
import io.lisops.foundation.autoconfigure.DiscoveryRemoteAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 使用真实本地 HTTP 验证官方 Feign 装配、服务发现、预算及秘密头边界。 */
class AgentRemoteClientTest {
    @Test void usesDiscoveryAndPropagatesIdentityWithoutRetryingRejectedCalls() throws Exception {
        List<String> identities = new CopyOnWriteArrayList<>();
        HttpServer server = server(exchange -> {
            identities.add(exchange.getRequestHeaders().getFirst("X-Lisops-Agent-Service-Token"));
            byte[] reply = "{\"accepted\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(exchange.getRequestURI().getPath().endsWith("register") ? 409 : 200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        try {
            context(server).run(context -> {
                assertThat(context).hasNotFailed();
                var client = context.getBean(AgentRemoteApis.Control.class);
                assertThat(client.authenticate(Map.of("agentId", "fixture", "credential", "private")).path("accepted").asBoolean()).isTrue();
                assertThatThrownBy(() -> client.register(Map.of())).isInstanceOf(io.lisops.foundation.http.ApiException.class);
                assertThat(identities).containsExactly("A".repeat(32), "A".repeat(32));
                var owner = context.getBean(AgentRemoteApis.OwnerProbe.class);
                assertThat(owner.probe(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), Map.of()).path("accepted").asBoolean()).isTrue();
            });
        } finally { server.stop(0); }
    }

    @Test void rejectsOversizedChunkedBodyBeforeJsonMapping() throws Exception {
        HttpServer server = server(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(("{\"padding\":\"" + "x".repeat(65536) + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            exchange.close();
        });
        try {
            context(server).run(context -> assertThatThrownBy(() -> context.getBean(AgentRemoteApis.Control.class).authenticate(Map.of()))
                    .isInstanceOf(feign.FeignException.class));
        } finally { server.stop(0); }
    }

    @Test void totalDeadlineIncludesSlowResponseBody() throws Exception {
        HttpServer server = server(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            try { Thread.sleep(3500); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            try { exchange.getResponseBody().write('}'); }
            finally { exchange.close(); }
        });
        try {
            context(server).run(context -> {
                long started = System.nanoTime();
                assertThatThrownBy(() -> context.getBean(AgentRemoteApis.Control.class).authenticate(Map.of()))
                        .isInstanceOf(feign.FeignException.class);
                assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(4));
            });
        } finally { server.stop(0); }
    }

    private ApplicationContextRunner context(HttpServer server) {
        return new ApplicationContextRunner().withUserConfiguration(ClientApplication.class).withPropertyValues(
                "spring.config.name=remote-client-test", "spring.cloud.nacos.discovery.enabled=false",
                "spring.cloud.loadbalancer.cache.enabled=false", "lisops.environment=test",
                "spring.cloud.discovery.client.simple.instances.lisops-test-control-plane[0].uri=http://127.0.0.1:" + server.getAddress().getPort());
    }

    private HttpServer server(com.sun.net.httpserver.HttpHandler handler) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();
        return server;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class,
            PlatformAutoConfiguration.class, DiscoveryRemoteAutoConfiguration.class})
    @Import(AgentRemoteConfiguration.class)
    static class ClientApplication {
        @Bean AgentServiceProperties agentServiceProperties() { return new AgentServiceProperties("A".repeat(32), true); }
        @Bean RuntimeProperties runtimeProperties() {
            return new RuntimeProperties("control-plane", "fixture", "test", new RuntimeProperties.Http("127.0.0.1", 0), null, null);
        }
    }
}
