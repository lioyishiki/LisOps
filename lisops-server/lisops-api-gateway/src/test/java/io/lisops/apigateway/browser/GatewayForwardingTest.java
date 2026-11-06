package io.lisops.apigateway.browser;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.lisops.apigateway.runtime.GatewayErrorWebExceptionHandler;
import io.lisops.apigateway.runtime.GatewayObservabilityFilter;
import io.lisops.apigateway.security.GatewayBrowserBoundaryFilter;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.observability.TracePropagation;
import io.lisops.foundation.observability.TracingConfiguration;
import io.lisops.foundation.security.BrowserSecurityProperties;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.reactive.context.ReactiveWebServerApplicationContext;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.loadbalancer.DefaultResponse;
import org.springframework.cloud.client.loadbalancer.EmptyResponse;
import org.springframework.cloud.client.loadbalancer.LoadBalancerProperties;
import org.springframework.cloud.gateway.config.GatewayAutoConfiguration;
import org.springframework.cloud.gateway.filter.NettyRoutingFilter;
import org.springframework.cloud.gateway.filter.NettyWriteResponseFilter;
import org.springframework.cloud.gateway.filter.ReactiveLoadBalancerClientFilter;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.loadbalancer.core.ReactorServiceInstanceLoadBalancer;
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

/** 通过真实 Netty 入口及真实 HTTP 上游验证官方 Gateway 完整链路与项目边界。 */
class GatewayForwardingTest {
    private static final String ORIGIN = "http://localhost:5173";
    private static final String METRICS_PATH = "/api/v1/hosts/9007199254740993/metrics/query";
    private static final String CONTROL_SERVICE = "lisops-test-control-plane";
    private HttpServer upstream;
    private ExecutorService responses;
    private ReactiveWebServerApplicationContext context;
    private ReactorServiceInstanceLoadBalancer balancing;
    private LoadBalancerClientFactory balancingFactory;
    private WebTestClient browser;
    private String gatewayOrigin;
    private volatile HttpHandler response;
    private volatile CapturedRequest captured;

    /**
     * 为每例启动随机回环上游与真实 Reactive 网关，发现只返回当前受控实例。
     *
     * @throws IOException 本地 HTTP 监听创建失败
     */
    @BeforeEach
    void startGateway() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        responses = Executors.newCachedThreadPool();
        upstream.setExecutor(responses);
        response = exchange -> respond(exchange, 200, "{}".getBytes(StandardCharsets.UTF_8));
        upstream.createContext("/", exchange -> {
            captured = new CapturedRequest(exchange.getRequestMethod(), exchange.getRequestURI(),
                    exchange.getRequestHeaders(), exchange.getRequestBody().readAllBytes());
            response.handle(exchange);
        });
        upstream.start();
        configureGateway("foundation-test", true);
    }

    /** 关闭真实网关、上游监听及慢响应线程，清理每例持有的网络资源。 */
    @AfterEach
    void stopGateway() {
        if (context != null) context.close();
        if (upstream != null) upstream.stop(0);
        if (responses != null) responses.shutdownNow();
    }

    /** 实际应用为 Reactive Netty，官方路由、负载均衡、转发及写出链均已启用。 */
    @Test
    void runsReactiveServerWithOfficialGatewayRoutingAndNettyFilters() {
        assertEquals("org.springframework.boot.web.embedded.netty.NettyWebServer", context.getWebServer().getClass().getName());
        assertEquals("reactive", context.getEnvironment().getProperty("spring.main.web-application-type"));
        assertNotNull(context.getBean(GatewayAutoConfiguration.class));
        assertNotNull(context.getBean(NettyRoutingFilter.class));
        assertNotNull(context.getBean(NettyWriteResponseFilter.class));
        assertNotNull(context.getBean(ReactiveLoadBalancerClientFilter.class));
        var routes = context.getBean(RouteLocator.class).getRoutes().collectList().block(Duration.ofSeconds(5));
        assertNotNull(routes);
        assertTrue(routes.stream().anyMatch(route -> route.getId().equals("business-api")));
        assertTrue(routes.stream().anyMatch(route -> route.getId().equals("foundation-diagnostic")));
        assertEquals(200, get("/api/v1/hosts").getStatus().value());
        assertNotNull(captured);
    }

    /** 原始字节、查询串、可信身份、允许头、多 Cookie 和错误状态均经过官方代理。 */
    @Test
    void officialProxyPreservesRawRequestAndWhitelistedResponse() {
        byte[] payload = "{\"主机\":\"原始字节\"}".getBytes(StandardCharsets.UTF_8);
        String query = "filter=a%2Fb+c&repeat=1&repeat=2&empty=";
        response = exchange -> {
            exchange.getResponseHeaders().add("Set-Cookie", "first=1; HttpOnly");
            exchange.getResponseHeaders().add("Set-Cookie", "second=2; Secure");
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Cache-Control", "private");
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=report.json");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.getResponseHeaders().set("X-Upstream-Secret", "hidden");
            respond(exchange, 409, payload);
        };
        var reply = mutation("/api/v1/hosts?" + query)
                .header("Cookie", "session=original").header("X-CSRF-Token", "csrf")
                .header("Authorization", "forged").header("X-User-Id", "forged")
                .header("X-Roles", "ADMIN").header("X-Lisops-Service-Token", "forged")
                .header("X-Lisops-Client-Address", "forged").header("X-Forwarded-For", "192.0.2.15")
                .header("X-Request-Id", "a".repeat(32)).bodyValue(payload).exchange().expectBody().returnResult();
        assertEquals(409, reply.getStatus().value());
        assertArrayEquals(payload, reply.getResponseBody());
        assertEquals("POST", captured.method());
        assertEquals(query, captured.uri().getRawQuery());
        assertArrayEquals(payload, captured.body());
        assertEquals("application/json", captured.headers().getFirst("Content-Type"));
        assertEquals("session=original", captured.headers().getFirst("Cookie"));
        assertEquals("csrf", captured.headers().getFirst("X-CSRF-Token"));
        assertEquals(ORIGIN, captured.headers().getFirst("Origin"));
        assertEquals("x".repeat(32), captured.headers().getFirst("X-Lisops-Service-Token"));
        assertEquals("127.0.0.1", captured.headers().getFirst("X-Lisops-Client-Address"));
        for (String name : List.of("Authorization", "X-User-Id", "X-Roles", "X-Forwarded-For"))
            assertNull(captured.headers().getFirst(name), name);
        assertEquals(reply.getResponseHeaders().getFirst("traceparent"), captured.headers().getFirst("traceparent"));
        assertEquals(reply.getResponseHeaders().getFirst("X-Request-Id"), captured.headers().getFirst("X-Request-Id"));
        assertEquals(2, reply.getResponseHeaders().getOrEmpty("Set-Cookie").size());
        assertTrue(reply.getResponseHeaders().getOrEmpty("Cache-Control").stream().anyMatch(header -> header.contains("no-store")));
        assertTrue(reply.getResponseHeaders().getOrEmpty("Cache-Control").stream().anyMatch(header -> header.contains("private")));
        assertEquals("attachment; filename=report.json", reply.getResponseHeaders().getFirst("Content-Disposition"));
        assertEquals("nosniff", reply.getResponseHeaders().getFirst("X-Content-Type-Options"));
        assertNull(reply.getResponseHeaders().getFirst("X-Upstream-Secret"));
        verify(balancing).choose(any());
        verify(balancingFactory).getInstance(CONTROL_SERVICE, ReactorServiceInstanceLoadBalancer.class);
    }

    /** 任务和定时计划的根入口、查询串与实际子资源均须经过同一官方业务路由。 */
    @Test
    void taskAndScheduleRootsAndChildrenReachControlPlane() {
        for (String path : List.of("/api/v1/tasks", "/api/v1/tasks?page=1&size=10", "/api/v1/tasks/catalog",
                "/api/v1/tasks/9007199254740993", "/api/v1/tasks/9007199254740993/events",
                "/api/v1/tasks/9007199254740993/output", "/api/v1/schedules",
                "/api/v1/schedules/9007199254740993", "/api/v1/schedules/9007199254740993/runs")) {
            assertEquals(200, get(path).getStatus().value(), path);
            assertEquals(URI.create(path), captured.uri(), path);
            assertEquals("GET", captured.method(), path);
            assertEquals("x".repeat(32), captured.headers().getFirst("X-Lisops-Service-Token"), path);
        }
        verify(balancingFactory, atLeastOnce()).getInstance(CONTROL_SERVICE, ReactorServiceInstanceLoadBalancer.class);
    }

    /** 新业务入口仍保留原始 HTTP 事实，Cookie 与 CSRF 继续交由控制面裁决身份和授权。 */
    @Test
    void taskAndScheduleMutationsPreserveHttpAndTrustedIdentityContract() {
        byte[] payload = "{\"name\":\"受控任务\"}".getBytes(StandardCharsets.UTF_8);
        String query = "filter=a%2Fb+c&repeat=1&repeat=2";
        response = exchange -> respond(exchange, 409, payload);
        for (String path : List.of("/api/v1/tasks", "/api/v1/tasks/9007199254740993/approve",
                "/api/v1/schedules", "/api/v1/schedules/9007199254740993/approvals")) {
            var reply = mutation(path + "?" + query).header("Cookie", "session=original")
                    .header("X-CSRF-Token", "csrf").header("Authorization", "forged")
                    .header("X-User-Id", "forged").header("X-Roles", "ADMIN")
                    .header("X-Lisops-Service-Token", "forged").header("X-Lisops-Client-Address", "forged")
                    .header("X-Forwarded-For", "192.0.2.15").bodyValue(payload).exchange().expectBody().returnResult();
            assertEquals(409, reply.getStatus().value(), path); assertArrayEquals(payload, reply.getResponseBody(), path);
            assertEquals("POST", captured.method(), path); assertEquals(path, captured.uri().getRawPath(), path);
            assertEquals(query, captured.uri().getRawQuery(), path); assertArrayEquals(payload, captured.body(), path);
            assertEquals("session=original", captured.headers().getFirst("Cookie"), path);
            assertEquals("csrf", captured.headers().getFirst("X-CSRF-Token"), path);
            assertEquals(ORIGIN, captured.headers().getFirst("Origin"), path);
            assertEquals("application/json", captured.headers().getFirst("Content-Type"), path);
            assertEquals("x".repeat(32), captured.headers().getFirst("X-Lisops-Service-Token"), path);
            assertEquals("127.0.0.1", captured.headers().getFirst("X-Lisops-Client-Address"), path);
            for (String name : List.of("Authorization", "X-User-Id", "X-Roles", "X-Forwarded-For"))
                assertNull(captured.headers().getFirst(name), path + ": " + name);
            assertEquals(reply.getResponseHeaders().getFirst("traceparent"), captured.headers().getFirst("traceparent"), path);
            assertEquals(reply.getResponseHeaders().getFirst("X-Request-Id"), captured.headers().getFirst("X-Request-Id"), path);
        }
    }

    /** 路由补齐不得扩大到相近前缀或内部机器入口，未开放路径也不能触发发现。 */
    @Test
    void similarTaskAndSchedulePathsRemainUnrouted() {
        for (String path : List.of("/api/v1/task", "/api/v1/tasks-extra", "/api/v1/tasks-extra/catalog",
                "/api/v1/task-templates", "/api/v1/schedule", "/api/v1/schedules-extra",
                "/api/v1/schedules-extra/runs", "/api/v1/scheduler", "/internal/tasks/v1/claim"))
            assertFailure(get(path), 404, "NOT_FOUND");
        verifyNoInteractions(balancing);
        assertNull(captured);
    }

    /** 任务和计划仍受来源、JSON、别名、实际请求预算及生产 HTTPS 边界保护。 */
    @Test
    void taskAndScheduleRoutesRetainBrowserAndRequestLimits() {
        for (String path : List.of("/api/v1/tasks", "/api/v1/schedules")) {
            assertFailure(request(HttpMethod.POST, path).contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{}").exchange().expectBody().returnResult(), 403, "BROWSER_REJECTED");
            assertFailure(request(HttpMethod.GET, path).header("Origin", "https://unapproved.example.test")
                    .exchange().expectBody().returnResult(), 403, "BROWSER_REJECTED");
            assertFailure(request(HttpMethod.POST, path).header("Origin", ORIGIN).contentType(MediaType.TEXT_PLAIN)
                    .bodyValue("{}").exchange().expectBody().returnResult(), 403, "BROWSER_REJECTED");
            assertFailure(mutation(path).bodyValue(new byte[65537]).exchange().expectBody().returnResult(), 400, "INVALID_ARGUMENT");
            assertFailure(get(path + "?" + "q".repeat(4097)), 400, "INVALID_ARGUMENT");
            assertFailure(get(path + ";alias"), 403, "BROWSER_REJECTED");
        }
        verifyNoInteractions(balancing); assertNull(captured);
        context.close(); configureGateway("foundation-test", false);
        assertFailure(get("/api/v1/tasks"), 403, "BROWSER_REJECTED");
        assertFailure(get("/api/v1/schedules"), 403, "BROWSER_REJECTED");
        verifyNoInteractions(balancing); assertNull(captured);
    }

    /** 新路由继续使用普通一 MiB 响应预算，不能借用指标或诊断接口的额外额度。 */
    @Test
    void taskAndScheduleResponsesKeepOrdinaryByteBudget() {
        response = exchange -> respondChunked(exchange, 1048577);
        assertFailure(get("/api/v1/tasks/9007199254740993/output"), 503, "ROUTE_UNAVAILABLE");
        assertFailure(get("/api/v1/schedules/9007199254740993/runs"), 503, "ROUTE_UNAVAILABLE");
        response = exchange -> respondChunked(exchange, 1048576);
        assertEquals(1048576, get("/api/v1/tasks/9007199254740993/output").getResponseBody().length);
        assertEquals(1048576, get("/api/v1/schedules/9007199254740993/runs").getResponseBody().length);
    }

    /** 请求恰好 64 KiB 可转发，多一字节必须在发现之前拒绝。 */
    @Test
    void requestBudgetRejectsBeforeDiscovery() {
        assertFailure(mutation("/api/v1/hosts").bodyValue(new byte[65537]).exchange().expectBody().returnResult(), 400, "INVALID_ARGUMENT");
        verifyNoInteractions(balancing);
        assertEquals(200, mutation("/api/v1/hosts").bodyValue(new byte[65536]).exchange().expectBody().returnResult().getStatus().value());
        assertEquals(65536, captured.body().length);
    }

    /** 通过真实分块请求验证未知 Content-Length 也按实际字节执行相同边界。 */
    @Test
    void unknownRequestLengthCannotBypassBudget() {
        var oversized = mutation("/api/v1/hosts").body(Flux.just(new byte[32768], new byte[32769]), byte[].class)
                .exchange().expectBody().returnResult();
        assertFailure(oversized, 400, "INVALID_ARGUMENT");
        verifyNoInteractions(balancing);
        var exact = mutation("/api/v1/hosts").body(Flux.just(new byte[32768], new byte[32768]), byte[].class)
                .exchange().expectBody().returnResult();
        assertEquals(200, exact.getStatus().value());
        assertEquals(65536, captured.body().length);
    }

    /** 查询串 4096 字符保持原样，超过边界必须在发现之前拒绝。 */
    @Test
    void queryBudgetPreservesExactBoundary() {
        assertFailure(get("/api/v1/hosts?" + "q".repeat(4097)), 400, "INVALID_ARGUMENT");
        verifyNoInteractions(balancing);
        assertEquals(200, get("/api/v1/hosts?" + "q".repeat(4096)).getStatus().value());
        assertEquals(4096, captured.uri().getRawQuery().length());
    }

    /** 未知长度及已声明长度响应均按真实字节限长，超限不得提交部分 200。 */
    @Test
    void ordinaryChunkedResponseIsBoundedBeforeCommit() {
        response = exchange -> respondChunked(exchange, 1048577);
        assertFailure(get("/api/v1/hosts"), 503, "ROUTE_UNAVAILABLE");
        response = exchange -> respond(exchange, 200, new byte[1048577]);
        assertFailure(get("/api/v1/hosts"), 503, "ROUTE_UNAVAILABLE");
        response = exchange -> respondChunked(exchange, 1048576);
        var exact = get("/api/v1/hosts");
        assertEquals(200, exact.getStatus().value());
        assertEquals(1048576, exact.getResponseBody().length);
    }

    /**
     * gzip 必须先由官方客户端解压，再执行实际字节预算；超限不得提交部分成功。
     *
     * @throws IOException 构造仅用于本地上游的 gzip 响应失败
     */
    @Test
    void gzipResponsesAreDecodedBeforeApplyingActualByteBudget() throws IOException {
        browser = browser.mutate().clientConnector(new ReactorClientHttpConnector(HttpClient.create().compress(false))).build();
        byte[] original = "{\"message\":\"压缩响应\"}".getBytes(StandardCharsets.UTF_8);
        byte[] compressed = gzip(original);
        response = exchange -> {
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            respond(exchange, 200, compressed);
        };
        var small = get("/api/v1/hosts");
        assertEquals(200, small.getStatus().value());
        assertArrayEquals(original, small.getResponseBody());
        assertNull(small.getResponseHeaders().getFirst("Content-Encoding"));

        byte[] oversized = gzip(new byte[1048577]);
        assertTrue(oversized.length < 1048576, "compressed bytes must fit while decoded bytes exceed the budget");
        response = exchange -> {
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            respond(exchange, 200, oversized);
        };
        assertFailure(get("/api/v1/hosts"), 503, "ROUTE_UNAVAILABLE");
    }

    /** 只有精确雪花指标查询允许 16 MiB，超限与相似路径保持普通错误预算。 */
    @Test
    void metricsResponseHasOnlyItsExactSixteenMiBBudget() {
        response = exchange -> respondChunked(exchange, 16777216);
        var exact = get(METRICS_PATH);
        assertEquals(200, exact.getStatus().value());
        assertEquals(16777216, exact.getResponseBody().length);
        response = exchange -> respondChunked(exchange, 16777217);
        assertFailure(get(METRICS_PATH), 503, "ROUTE_UNAVAILABLE");
        response = exchange -> respondChunked(exchange, 1048577);
        assertFailure(get(METRICS_PATH + "/extra"), 503, "ROUTE_UNAVAILABLE");
    }

    /** 指标预算复用正 BIGINT 身份边界，旧 UUID 和非规范文本不能获得额外额度。 */
    @Test
    void metricsBudgetRequiresCanonicalSnowflakeIdentity() {
        for (String id : List.of("1", "9007199254740993", "9223372036854775807")) {
            assertEquals(16777216, GatewayPolicies.maximumResponse(URI.create("https://localhost/api/v1/hosts/" + id + "/metrics/query")), id);
        }
        for (String id : List.of("", "0", "01", "-1", "+1", "1.0", "9223372036854775808",
                "10000000000000000000", "11111111-1111-4111-8111-111111111111", "1/extra")) {
            assertEquals(1048576, GatewayPolicies.maximumResponse(URI.create("https://localhost/api/v1/hosts/" + id + "/metrics/query")), id);
        }
        assertEquals(1048576, GatewayPolicies.maximumResponse(URI.create("https://localhost/api/v1/hosts/metrics/query")));
    }

    /** HEAD 的表示长度不计作实际正文，普通空 304 仍须保持无正文状态。 */
    @Test
    void headRepresentationLengthAndEmptyNotModifiedRemainBodyless() {
        response = exchange -> {
            exchange.getResponseHeaders().set("Content-Length", "2097152");
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        };
        var headReply = request(HttpMethod.HEAD, "/api/v1/hosts").exchange().expectBody().returnResult();
        assertEquals(200, headReply.getStatus().value());
        assertTrue(headReply.getResponseBody() == null || headReply.getResponseBody().length == 0);
        response = exchange -> {
            exchange.sendResponseHeaders(304, -1);
            exchange.close();
        };
        var notModified = get("/api/v1/hosts");
        assertEquals(304, notModified.getStatus().value());
        assertTrue(notModified.getResponseBody() == null || notModified.getResponseBody().length == 0);
    }

    /** GET 与 HEAD 丢弃浏览器正文，官方空正文长度只允许缺省或零。 */
    @Test
    void getAndHeadDiscardIncomingBodiesAndRebuildFraming() {
        assertEquals(200, request(HttpMethod.GET, "/api/v1/hosts").bodyValue("ignored").exchange().expectBody().returnResult().getStatus().value());
        assertEquals(0, captured.body().length);
        assertTrue(captured.headers().getFirst("Content-Length") == null
                || "0".equals(captured.headers().getFirst("Content-Length")));
        response = exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        };
        assertEquals(200, request(HttpMethod.HEAD, "/api/v1/hosts").bodyValue("ignored").exchange().expectBody().returnResult().getStatus().value());
        assertEquals(0, captured.body().length);
        assertTrue(captured.headers().getFirst("Content-Length") == null
                || "0".equals(captured.headers().getFirst("Content-Length")));
    }

    /** 合成诊断使用独立 256 KiB 预算、固定 JSON 与追踪合同，不得传播浏览器 Cookie。 */
    @Test
    void diagnosticFixtureKeepsItsOwnBudgetAndTraceWithoutCookies() {
        response = exchange -> respondChunked(exchange, 262145);
        assertFailure(request(HttpMethod.POST, "/foundation/ai/diagnose").bodyValue("{}").exchange().expectBody().returnResult(), 503, "ROUTE_UNAVAILABLE");
        response = exchange -> respondChunked(exchange, 262144);
        var exact = request(HttpMethod.POST, "/foundation/ai/diagnose").header("Cookie", "must-not-forward")
                .bodyValue("{}").exchange().expectBody().returnResult();
        assertEquals(200, exact.getStatus().value());
        assertEquals(262144, exact.getResponseBody().length);
        assertEquals(MediaType.APPLICATION_JSON, exact.getResponseHeaders().getContentType());
        assertNull(captured.headers().getFirst("Cookie"));
        assertNull(captured.headers().getFirst("X-Lisops-Service-Token"));
        assertEquals(exact.getResponseHeaders().getFirst("traceparent"), captured.headers().getFirst("traceparent"));
    }

    /** 成功响应头之后持续送达的慢正文仍由普通五秒绝对总期限取消。 */
    @Test
    void ordinaryDeadlineIncludesSlowBodyAfterSuccessfulHeaders() {
        AtomicInteger chunks = new AtomicInteger();
        response = exchange -> slowBody(exchange, chunks);
        long started = System.nanoTime();
        assertFailure(get("/api/v1/hosts"), 503, "ROUTE_UNAVAILABLE");
        long elapsed = Duration.ofNanos(System.nanoTime() - started).toMillis();
        assertTrue(chunks.get() >= 10, "the response must have streamed before cancellation");
        assertTrue(elapsed >= 4500 && elapsed < 7000, "the five-second deadline must include the body: " + elapsed);
    }

    /** 合成三秒总期限同样覆盖已经成功返回响应头的持续慢正文。 */
    @Test
    void diagnosticDeadlineIncludesSlowBodyAfterSuccessfulHeaders() {
        AtomicInteger chunks = new AtomicInteger();
        response = exchange -> slowBody(exchange, chunks);
        long started = System.nanoTime();
        assertFailure(request(HttpMethod.POST, "/foundation/ai/diagnose").bodyValue("{}").exchange().expectBody().returnResult(), 503, "ROUTE_UNAVAILABLE");
        long elapsed = Duration.ofNanos(System.nanoTime() - started).toMillis();
        assertTrue(chunks.get() >= 10, "the diagnostic response must have streamed before cancellation");
        assertTrue(elapsed >= 2500 && elapsed < 5000, "the three-second deadline must include the body: " + elapsed);
    }

    /** 普通、证据、诊断及合成路径继续共用明确的 5、13、3 秒总期限政策。 */
    @Test
    void deadlinePoliciesKeepEvidenceAndDiagnosticAllowance() {
        assertEquals(Duration.ofSeconds(5), GatewayPolicies.deadline(URI.create("https://localhost/api/v1/hosts")));
        assertEquals(Duration.ofSeconds(13), GatewayPolicies.deadline(URI.create("https://localhost/api/v1/evidence/one")));
        assertEquals(Duration.ofSeconds(13), GatewayPolicies.deadline(URI.create("https://localhost/api/v1/hosts/one/diagnostic-query")));
        assertEquals(Duration.ofSeconds(3), GatewayPolicies.deadline(URI.create("http://localhost/foundation/ai/diagnose")));
    }

    /** 上游接收 GET 后断连时不得重放，真实请求计数必须保持一次。 */
    @Test
    void upstreamDisconnectDoesNotReplayTheRequest() {
        AtomicInteger attempts = new AtomicInteger();
        response = exchange -> {
            attempts.incrementAndGet();
            exchange.close();
        };
        assertFailure(get("/api/v1/hosts"), 503, "ROUTE_UNAVAILABLE");
        assertEquals(1, attempts.get());
    }

    /** 禁止自动跟随重定向，发现空值和异常继续映射为不泄露详情的固定错误。 */
    @Test
    void redirectsAreNotFollowedAndDiscoveryFailuresAreOpaque() {
        AtomicInteger attempts = new AtomicInteger();
        response = exchange -> {
            attempts.incrementAndGet();
            exchange.getResponseHeaders().set("Location", "/would-follow");
            respond(exchange, 302, "redirect".getBytes(StandardCharsets.UTF_8));
        };
        var redirect = get("/api/v1/hosts");
        assertEquals(302, redirect.getStatus().value());
        assertEquals("/api/v1/hosts", captured.uri().getPath());
        assertNull(redirect.getResponseHeaders().getFirst("Location"));
        assertEquals(1, attempts.get());
        when(balancing.choose(any())).thenReturn(Mono.just(new EmptyResponse()));
        assertFailure(get("/api/v1/hosts"), 503, "ROUTE_UNAVAILABLE");
        when(balancing.choose(any())).thenReturn(Mono.error(new IllegalStateException("private discovery details")));
        assertFailure(get("/api/v1/hosts"), 503, "ROUTE_UNAVAILABLE");
        assertEquals(1, attempts.get());
    }

    /** 业务路由保持可达，Reactive 安全链拒绝错误来源、路径别名与生产明文入口。 */
    @Test
    void routesRemainBehindTheReactiveSecurityBoundary() {
        for (String group : List.of("auth", "users", "roles", "hosts", "host-groups", "audit-events",
                "agents", "metrics", "alert-rules", "alerts", "tasks", "schedules", "notifications", "evidence", "permissions")) {
            assertEquals(200, get("/api/v1/" + group).getStatus().value(), group);
        }
        clearInvocations(balancing);
        assertFailure(request(HttpMethod.POST, "/api/v1/hosts").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}").exchange().expectBody().returnResult(), 403, "BROWSER_REJECTED");
        assertFailure(get("/api/v1/hosts;alias"), 403, "BROWSER_REJECTED");
        verifyNoInteractions(balancing);
        context.close();
        configureGateway("foundation-test", false);
        assertFailure(get("/api/v1/hosts"), 403, "BROWSER_REJECTED");
        verifyNoInteractions(balancing);
    }

    /** 开发明文例外不得把官方负载均衡发现结果转向非回环地址。 */
    @Test
    void explicitPlaintextModeRejectsNonLoopbackDiscovery() {
        when(balancing.choose(any())).thenReturn(Mono.just(new DefaultResponse(
                new DefaultServiceInstance("remote", CONTROL_SERVICE, "192.0.2.1", 80, false))));
        assertFailure(get("/api/v1/hosts"), 503, "ROUTE_UNAVAILABLE");
        assertNull(captured);
    }

    /** 合成诊断离开 foundation-test 后不能注册为生产路由或触发发现。 */
    @Test
    void diagnosticFixtureIsAbsentOutsideItsTestProfile() {
        context.close();
        configureGateway("local", true);
        assertEquals(404, request(HttpMethod.POST, "/foundation/ai/diagnose").bodyValue("{}").exchange().expectBody().returnResult().getStatus().value());
        verifyNoInteractions(balancing);
        assertNull(captured);
    }

    /**
     * 启动官方 Gateway 自动配置及生产过滤器，客户端通过网络访问随机 Netty 端口。
     *
     * @param profile 控制合成诊断路由的真实 Spring profile
     * @param localHttp 是否启用仅限回环的明文传输例外
     */
    private void configureGateway(String profile, boolean localHttp) {
        context = (ReactiveWebServerApplicationContext) new SpringApplicationBuilder(ReactiveConfiguration.class)
                .web(WebApplicationType.REACTIVE).profiles(profile).properties(
                        "spring.config.name=gateway-forwarding-test", "spring.main.web-application-type=reactive",
                        "spring.cloud.gateway.server.webflux.filter.json-to-grpc.enabled=false",
                        "lisops.role=api-gateway", "lisops.instance-id=gateway-test", "lisops.environment=test",
                        "lisops.http.host=127.0.0.1", "lisops.http.port=18081",
                        "server.address=127.0.0.1", "server.port=0", "server.max-http-request-header-size=16384",
                        "server.netty.max-initial-line-length=16384",
                        "spring.cloud.nacos.discovery.enabled=false", "spring.cloud.nacos.config.enabled=false",
                        "spring.cloud.loadbalancer.cache.enabled=false", "test.local-http=" + localHttp,
                        "spring.cloud.gateway.server.webflux.httpclient.max-header-size=16384",
                        "spring.jmx.enabled=false", "logging.level.root=WARN").run();
        balancing = context.getBean(ReactorServiceInstanceLoadBalancer.class);
        balancingFactory = context.getBean(LoadBalancerClientFactory.class);
        when(balancing.choose(any())).thenReturn(Mono.just(new DefaultResponse(new DefaultServiceInstance(
                "local", CONTROL_SERVICE, "127.0.0.1", upstream.getAddress().getPort(), false))));
        gatewayOrigin = "http://127.0.0.1:" + context.getWebServer().getPort();
        browser = WebTestClient.bindToServer().baseUrl(gatewayOrigin).responseTimeout(Duration.ofSeconds(20))
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(18 * 1024 * 1024)).build();
        clearInvocations(balancing, balancingFactory);
    }

    /**
     * 创建保留原始路径与查询转义的真实请求，不经过 URI 模板重新编码。
     *
     * @param method 当前请求的原始 HTTP 方法
     * @param path 含原始查询串的受控测试路径
     * @return 可继续添加头及正文的请求
     */
    private WebTestClient.RequestBodySpec request(HttpMethod method, String path) {
        return browser.method(method).uri(URI.create(gatewayOrigin + path));
    }

    /**
     * 创建满足精确来源和 JSON 类型约束的浏览器修改请求。
     *
     * @param path 当前业务路径
     * @return 带允许来源及 JSON 媒体类型的请求
     */
    private WebTestClient.RequestBodySpec mutation(String path) {
        return request(HttpMethod.POST, path).header(HttpHeaders.ORIGIN, ORIGIN).contentType(MediaType.APPLICATION_JSON);
    }

    /**
     * 发起 GET 并等待完整响应，实际客户端也配置足够的指标正文解码预算。
     *
     * @param path 原始路径和查询串
     * @return 包含实际网络状态、头及完整字节正文的响应
     */
    private EntityExchangeResult<byte[]> get(String path) {
        return request(HttpMethod.GET, path).exchange().expectBody().returnResult();
    }

    /**
     * 核对固定错误信封，确保没有提交上游部分成功或泄漏基础设施详情。
     *
     * @param reply 通过真实 Netty 入口取得的完整响应
     * @param status 预期公开 HTTP 状态
     * @param code 预期公开错误码
     */
    private static void assertFailure(EntityExchangeResult<byte[]> reply, int status, String code) {
        assertEquals(status, reply.getStatus().value());
        assertNotNull(reply.getResponseBody());
        String body = new String(reply.getResponseBody(), StandardCharsets.UTF_8);
        assertTrue(body.contains("\"code\":\"" + code + "\""), body);
        for (String secret : List.of("1048576", "262144", "16777216", "private discovery", "127.0.0.1"))
            assertFalse(body.contains(secret), body);
    }

    /**
     * 发送有限原始响应并可靠关闭真实上游交换。
     *
     * @param exchange 真实本地服务端交换
     * @param status 上游状态码
     * @param content 上游原始字节
     * @throws IOException 上游响应写入失败
     */
    private static void respond(HttpExchange exchange, int status, byte[] content) throws IOException {
        exchange.sendResponseHeaders(status, content.length);
        try (var body = exchange.getResponseBody()) { body.write(content); }
        finally { exchange.close(); }
    }

    /**
     * 不声明响应长度，以真实分块正文验证读取过程中的超限检查。
     *
     * @param exchange 真实本地服务端交换
     * @param size 需要写出的字节数
     * @throws IOException 上游响应写入失败
     */
    private static void respondChunked(HttpExchange exchange, int size) throws IOException {
        exchange.sendResponseHeaders(200, 0);
        try (var body = exchange.getResponseBody()) { body.write(new byte[size]); }
        finally { exchange.close(); }
    }

    /**
     * 使用 JDK gzip 编码构造真实上游字节，避免由测试客户端代替网关执行解压。
     *
     * @param content 上游压缩前的实际正文
     * @return 已结束 gzip 尾部的完整压缩字节
     * @throws IOException gzip 编码失败
     */
    private static byte[] gzip(byte[] content) throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(compressed)) { gzip.write(content); }
        return compressed.toByteArray();
    }

    /**
     * 每 100 毫秒发送一个字节，区分完整总期限与只在空闲时触发的读取超时。
     *
     * @param exchange 真实本地服务端交换
     * @param chunks 已经成功送达的响应分块计数
     * @throws IOException 发送响应头失败
     */
    private static void slowBody(HttpExchange exchange, AtomicInteger chunks) throws IOException {
        exchange.sendResponseHeaders(200, 0);
        try (var body = exchange.getResponseBody()) {
            for (int sequence = 0; sequence < 100; sequence++) {
                body.write('x');
                body.flush();
                chunks.incrementAndGet();
                Thread.sleep(100);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException cancelled) {
            // 网关总期限取消后，服务端继续写入会收到关闭连接错误。
        } finally { exchange.close(); }
    }

    /**
     * 记录上游实际观察的网络内容，证明断言经过完整路由和 HTTP 转发。
     *
     * @param method 上游实际收到的方法
     * @param uri 上游实际收到的原始路径及查询串
     * @param headers 上游实际收到的头
     * @param body 上游实际读取的正文字节
     */
    private record CapturedRequest(String method, URI uri, com.sun.net.httpserver.Headers headers, byte[] body) {}

    /** 自动装配真实 Gateway WebFlux 与 Netty，仅替换外部实例发现为受控目标。 */
    @TestConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration(excludeName = {
            "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
            "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration"})
    @Import({GatewayRoutesConfiguration.class, GatewayRequestPolicyFilter.class, GatewayResponseBudgetFilter.class,
            GatewayTargetPolicyFilter.class, GatewayObservabilityFilter.class, GatewayBrowserBoundaryFilter.class,
            GatewayErrorWebExceptionHandler.class, TracingConfiguration.class, TracePropagation.class})
    static class ReactiveConfiguration {
        /** @return 官方负载均衡选择合同的受控外部发现目标 */
        @Bean
        ReactorServiceInstanceLoadBalancer balancing() { return mock(ReactorServiceInstanceLoadBalancer.class); }

        /**
         * 将官方 Gateway 负载均衡过滤器连接到受控发现目标，其余转发链保持真实。
         *
         * @param balancing 当前例可调整的外部目标选择器
         * @return 为当前环境服务名提供目标与官方默认属性的发现工厂
         */
        @Bean
        LoadBalancerClientFactory loadBalancerClientFactory(ReactorServiceInstanceLoadBalancer balancing) {
            LoadBalancerClientFactory factory = mock(LoadBalancerClientFactory.class);
            when(factory.getInstance(CONTROL_SERVICE, ReactorServiceInstanceLoadBalancer.class)).thenReturn(balancing);
            when(factory.getProperties(anyString())).thenReturn(new LoadBalancerProperties());
            return factory;
        }

        /** @return 与生产相同的 test 环境、回环监听及 API 网关角色合同 */
        @Bean
        RuntimeProperties runtime() {
            return new RuntimeProperties("api-gateway", "gateway-test", "test", new RuntimeProperties.Http("127.0.0.1", 18081), null, null);
        }

        /**
         * 提供固定无认证效力的测试材料，生产模式只允许 HTTPS 来源。
         *
         * @param environment 当前例显式设置的本地 HTTP 开关
         * @return 没有外部秘密、恢复目录为绝对路径的浏览器边界配置
         */
        @Bean
        BrowserSecurityProperties security(Environment environment) {
            boolean localHttp = environment.getProperty("test.local-http", Boolean.class, true);
            return new BrowserSecurityProperties(List.of(localHttp ? ORIGIN : "https://localhost:5173"), localHttp,
                    "x".repeat(32), Path.of(".").toAbsolutePath(), "key", "key-id");
        }
    }
}
