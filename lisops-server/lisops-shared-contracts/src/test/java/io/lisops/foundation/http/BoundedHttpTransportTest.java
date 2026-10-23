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

class BoundedHttpTransportTest {
    private HttpServer server;
    private ExecutorService responses;
    private URI endpoint;

    @BeforeEach void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        responses = Executors.newCachedThreadPool();
        server.setExecutor(responses);
        server.start();
        endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach void stopServer() {
        RequestContext.clear();
        server.stop(0);
        responses.shutdownNow();
    }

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
                // A timed-out client closes this real response stream.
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
