package io.lisops.foundation.http;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.alibaba.nacos.api.naming.pojo.Instance;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.integration.TimeSeriesClient;
import io.lisops.foundation.registry.GatewayFixtureRoute;
import io.lisops.foundation.registry.ServiceRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.Request;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 使用真实本地 HTTP 流验证总期限、分块响应上限和网关安全错误映射。 */
class BoundedHttpTransportTest {
    private HttpServer server;
    private ExecutorService responses;
    private URI endpoint;

    /**
     * 启动随机回环端口的真实 HTTP 服务及响应执行器。
     *
     * @throws IOException 网络、请求正文或受控资源读取失败
     */
    @BeforeEach void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        responses = Executors.newCachedThreadPool();
        server.setExecutor(responses);
        server.start();
        endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    /** 清理请求上下文、HTTP 监听和响应线程，避免测试资源残留。 */
    @AfterEach void stopServer() {
        RequestContext.clear();
        server.stop(0);
        responses.shutdownNow();
    }

    /**
     * 验证响应头成功后持续慢正文仍被总调用期限终止。
     *
     * @throws Exception 真实本地 HTTP 服务、响应流或路由夹具调用失败
     */
    @Test void metricsDeadlineIncludesSlowBodyAfterSuccessfulHeaders() throws Exception {
        AtomicInteger sentChunks = new AtomicInteger();
        server.createContext("/health", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var body = exchange.getResponseBody()) {
                for (int sequence = 0; sequence < 100; sequence++) {
                    body.write('x');
                    body.flush();
                    sentChunks.incrementAndGet();
                    Thread.sleep(30);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException cancelled) {
                // 客户端超时会关闭真实响应流，此处的写失败是被测取消行为的预期结果。
            } finally { exchange.close(); }
        });
        var properties = new DependencyProperties(null, null, null, null,
                new DependencyProperties.Metrics(endpoint, Duration.ofMillis(180)), null);
        var client = new TimeSeriesClient(properties, new ObjectMapper());
        long started = System.nanoTime();
        try {
            assertThrows(IOException.class, client::available);
            assertTrue(sentChunks.get() > 0, "the HTTP response body must have started before timeout");
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toMillis() < 1000);
        } finally { client.close(); }
    }

    /**
     * 验证未知长度超限响应失败，后续恰好上限的请求仍可成功。
     *
     * @throws Exception 真实本地 HTTP 服务、响应流或路由夹具调用失败
     */
    @Test void chunkedBodyOverLimitIsRejectedAndNextRequestStillWorks() throws Exception {
        server.createContext("/over", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var body = exchange.getResponseBody()) {
                body.write(new byte[65537]);
            } finally { exchange.close(); }
        });
        server.createContext("/exact", exchange -> {
            exchange.sendResponseHeaders(200, 65536);
            try (var body = exchange.getResponseBody()) {
                body.write(new byte[65536]);
            } finally { exchange.close(); }
        });
        try (var client = new BoundedHttpTransport(Duration.ofSeconds(1), Duration.ofSeconds(1), 65536)) {
            IOException oversized = assertThrows(IOException.class,
                    () -> client.exchange(new Request.Builder().url(endpoint.resolve("/over").toString()).build()));
            assertEquals("HTTP_RESPONSE_TOO_LARGE", oversized.getMessage());
            var exact = client.exchange(new Request.Builder().url(endpoint.resolve("/exact").toString()).build());
            assertEquals(200, exact.statusCode());
            assertEquals(65536, exact.body().length);
        }
    }

    /**
     * 验证网关遇到超限后端正文仅返回稳定公开错误，不暴露大小或上游细节。
     *
     * @throws Exception 真实本地 HTTP 服务、响应流或路由夹具调用失败
     */
    @Test void gatewayRejectsOversizedBackendBodyWithStablePublicError() throws Exception {
        server.createContext("/foundation/ai/diagnose", exchange -> {
            exchange.sendResponseHeaders(200, 262145);
            try (var body = exchange.getResponseBody()) {
                body.write(new byte[262145]);
            } finally { exchange.close(); }
        });
        ServiceRegistry registry = mock(ServiceRegistry.class);
        Instance instance = new Instance();
        instance.setIp("127.0.0.1");
        instance.setPort(server.getAddress().getPort());
        when(registry.instances("control-plane")).thenReturn(List.of(instance));
        RequestContext.attach(new RequestContext("request", "1".repeat(32), "2".repeat(16),
                "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01"));
        var gateway = new GatewayFixtureRoute(registry);
        try {
            ApiException failure = assertThrows(ApiException.class, () -> gateway.diagnose("{}".getBytes()));
            assertEquals("ROUTE_UNAVAILABLE", failure.code());
            assertEquals(503, failure.status().value());
            assertFalse(failure.getMessage().contains("262145"));
        } finally { gateway.close(); }
    }
}
