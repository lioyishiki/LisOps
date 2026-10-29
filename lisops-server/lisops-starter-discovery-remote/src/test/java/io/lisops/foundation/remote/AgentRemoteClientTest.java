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
    /**
     * 验证发现服务与精确归属调用都传播专用身份，且业务拒绝不会触发框架重试。
     *
     * @throws Exception 无法创建本地 HTTP 测试服务器或绑定回环监听地址
     */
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

    /**
     * 验证没有声明长度的分块响应仍受真实字节预算限制，避免超量正文进入 JSON 映射。
     *
     * @throws Exception 无法创建本地 HTTP 测试服务器或绑定回环监听地址
     */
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

    /**
     * 验证总调用期限覆盖已发送响应头但迟迟未结束的正文，防止慢响应无限占用调用。
     *
     * @throws Exception 无法创建本地 HTTP 测试服务器或绑定回环监听地址
     */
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

    /**
     * 以真实本地 HTTP 地址替代发现实例，隔离 Nacos 网络依赖并验证实际 Feign 自动装配。
     *
     * @param server 已启动且由调用方负责停止的本地测试服务器
     * @return 使用当前服务器端口及独立测试环境配置的 Spring 上下文运行器
     */
    private ApplicationContextRunner context(HttpServer server) {
        return new ApplicationContextRunner().withUserConfiguration(ClientApplication.class).withPropertyValues(
                "spring.config.name=remote-client-test", "spring.cloud.nacos.discovery.enabled=false",
                "spring.cloud.loadbalancer.cache.enabled=false", "lisops.environment=test",
                "spring.cloud.discovery.client.simple.instances.lisops-test-control-plane[0].uri=http://127.0.0.1:" + server.getAddress().getPort());
    }

    /**
     * 在随机回环端口启动测试服务，避免占用固定端口或对外暴露测试处理器。
     *
     * @param handler 用于模拟远程接口响应或时序的请求处理器
     * @return 已启动的本地服务器，调用方必须在 finally 中停止
     * @throws Exception 回环监听地址绑定或本地服务器创建失败
     */
    private HttpServer server(com.sun.net.httpserver.HttpHandler handler) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();
        return server;
    }

    /**
     * 仅装配远程调用所需的测试依赖，隔离数据库和正式平台自动配置。
     */
    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class,
            PlatformAutoConfiguration.class, DiscoveryRemoteAutoConfiguration.class})
    @Import(AgentRemoteConfiguration.class)
    static class ClientApplication {
        /**
         * 提供固定测试服务身份并显式允许回环 HTTP，以验证真实请求的身份头。
         *
         * @return 仅用于本地测试的专用服务身份与回环传输配置
         */
        @Bean AgentServiceProperties agentServiceProperties() { return new AgentServiceProperties("A".repeat(32), true); }
        /**
         * 将服务发现名称固定到独立测试环境，并使用回环监听边界。
         *
         * @return 控制面测试角色、实例及环境的运行配置
         */
        @Bean RuntimeProperties runtimeProperties() {
            return new RuntimeProperties("control-plane", "fixture", "test", new RuntimeProperties.Http("127.0.0.1", 0), null, null);
        }
    }
}
