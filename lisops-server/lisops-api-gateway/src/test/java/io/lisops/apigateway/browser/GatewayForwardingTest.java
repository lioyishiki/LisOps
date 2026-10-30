package io.lisops.apigateway.browser;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.http.ApiExceptionHandler;
import io.lisops.foundation.http.TraceFilter;
import io.lisops.foundation.observability.TracePropagation;
import io.lisops.foundation.observability.TracingConfiguration;
import io.lisops.foundation.security.BrowserBoundaryFilter;
import io.lisops.foundation.security.BrowserSecurityProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.cloud.gateway.server.mvc.config.GatewayMvcProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.function.ServerRequest;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** 以真实 HTTP 上游验证官方代理与 Servlet 安全链的公开合同及完整正文预算。 */
class GatewayForwardingTest {
    private static final String ORIGIN = "http://localhost:5173";
    private static final String METRICS_PATH = "/api/v1/hosts/9007199254740993/metrics/query";
    private HttpServer upstream;
    private ExecutorService responses;
    private AnnotationConfigWebApplicationContext context;
    private SimpleMeterRegistry meters;
    private LoadBalancerClient balancing;
    private MockMvc mvc;
    private volatile HttpHandler response;
    private volatile CapturedRequest captured;

    /**
     * 创建随机回环上游及最小 MVC 上下文，不启动注册中心或业务数据库。
     *
     * @throws IOException 创建本地 HTTP 监听失败
     */
    @BeforeEach void startGateway() throws IOException {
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

    /** 清理 Spring 请求工厂、监听、指标及响应线程，取消测试中的慢响应。 */
    @AfterEach void stopGateway() {
        context.close();
        meters.close();
        upstream.stop(0);
        responses.shutdownNow();
    }

    /**
     * 验证字节、原始查询、允许头、可信身份、多 Cookie 及上游错误状态均经过官方代理。
     *
     * @throws Exception MVC 请求或真实上游转发失败
     */
    @Test void officialProxyPreservesRawRequestAndWhitelistedResponse() throws Exception {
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
        var reply = mvc.perform(mutation("/api/v1/hosts").content(payload)
                .header("Cookie", "session=original").header("X-CSRF-Token", "csrf")
                .header("Authorization", "forged").header("X-User-Id", "forged")
                .header("X-Roles", "ADMIN").header("X-Lisops-Service-Token", "forged")
                .header("X-Lisops-Client-Address", "forged").header("X-Request-Id", "a".repeat(32))
                .with(request -> { request.setQueryString(query); request.setRemoteAddr("192.0.2.15"); return request; }))
                .andReturn().getResponse();
        assertEquals(409, reply.getStatus());
        assertArrayEquals(payload, reply.getContentAsByteArray());
        assertEquals("POST", captured.method());
        assertEquals(query, captured.uri().getRawQuery());
        assertArrayEquals(payload, captured.body());
        assertEquals("application/json", captured.headers().getFirst("Content-Type"));
        assertEquals("session=original", captured.headers().getFirst("Cookie"));
        assertEquals("csrf", captured.headers().getFirst("X-CSRF-Token"));
        assertEquals(ORIGIN, captured.headers().getFirst("Origin"));
        assertEquals("x".repeat(32), captured.headers().getFirst("X-Lisops-Service-Token"));
        assertEquals("192.0.2.15", captured.headers().getFirst("X-Lisops-Client-Address"));
        for (String name : List.of("Authorization", "X-User-Id", "X-Roles")) assertNull(captured.headers().getFirst(name));
        assertEquals(reply.getHeader("traceparent"), captured.headers().getFirst("traceparent"));
        assertEquals(reply.getHeader("X-Request-Id"), captured.headers().getFirst("X-Request-Id"));
        assertEquals(2, reply.getHeaders("Set-Cookie").size());
        assertTrue(reply.getHeaders("Cache-Control").contains("no-store"));
        assertTrue(reply.getHeaders("Cache-Control").contains("private"));
        assertEquals("attachment; filename=report.json", reply.getHeader("Content-Disposition"));
        assertEquals("nosniff", reply.getHeader("X-Content-Type-Options"));
        assertNull(reply.getHeader("X-Upstream-Secret"));
        verify(balancing).choose("lisops-test-control-plane");
    }

    /**
     * 验证请求恰好 64 KiB 可转发，多一字节在发现前返回原参数错误。
     *
     * @throws Exception MVC 请求或真实上游转发失败
     */
    @Test void requestBudgetRejectsBeforeDiscovery() throws Exception {
        var oversized = mvc.perform(mutation("/api/v1/hosts").content(new byte[65537])).andReturn().getResponse();
        assertFailure(oversized, 400, "INVALID_ARGUMENT");
        verifyNoInteractions(balancing);
        assertEquals(200, mvc.perform(mutation("/api/v1/hosts").content(new byte[65536])).andReturn().getResponse().getStatus());
        assertEquals(65536, captured.body().length);
    }

    /**
     * 验证没有 Content-Length 的正文仍执行相同字节边界。
     *
     * @throws IOException 读取内存 Servlet 流失败
     */
    @Test void unknownRequestLengthCannotBypassBudget() throws IOException {
        var request = new MockHttpServletRequest() {
            /**
             * 模拟未声明正文长度的请求，确保网关仍按实际读取字节执行预算。
             *
             * @return -1，表示客户端未声明正文长度
             */
            @Override public int getContentLength() { return -1; }
            /**
             * 模拟长整数形式的未知正文长度，防止预算依赖 Content-Length。
             *
             * @return -1，表示客户端未声明长整数正文长度
             */
            @Override public long getContentLengthLong() { return -1; }
        };
        request.setMethod("POST");
        request.setRequestURI("/api/v1/hosts");
        request.setContent(new byte[65536]);
        assertEquals(65536, BufferedGatewayRequest.read(ServerRequest.create(request, List.of())).servletRequest().getInputStream().readAllBytes().length);
        request.setContent(new byte[65537]);
        assertThrows(ApiException.class, () -> BufferedGatewayRequest.read(ServerRequest.create(request, List.of())));
    }

    /**
     * 验证查询 4096 字符边界，并保持拒绝早于服务发现。
     *
     * @throws Exception MVC 请求或真实上游转发失败
     */
    @Test void queryBudgetPreservesExactBoundary() throws Exception {
        var oversized = mvc.perform(get("/api/v1/hosts").with(request -> { request.setQueryString("q".repeat(4097)); return request; }))
                .andReturn().getResponse();
        assertFailure(oversized, 400, "INVALID_ARGUMENT");
        verifyNoInteractions(balancing);
        assertEquals(200, mvc.perform(get("/api/v1/hosts").with(request -> { request.setQueryString("q".repeat(4096)); return request; }))
                .andReturn().getResponse().getStatus());
        assertEquals(4096, captured.uri().getRawQuery().length());
    }

    /**
     * 验证未知长度响应恰好 1 MiB 可用，超限失败时不提交部分成功正文。
     *
     * @throws Exception MVC 请求或真实上游转发失败
     */
    @Test void ordinaryChunkedResponseIsBoundedBeforeCommit() throws Exception {
        response = exchange -> respondChunked(exchange, 1048577);
        assertFailure(mvc.perform(get("/api/v1/hosts")).andReturn().getResponse(), 503, "ROUTE_UNAVAILABLE");
        response = exchange -> respond(exchange, 200, new byte[1048577]);
        assertFailure(mvc.perform(get("/api/v1/hosts")).andReturn().getResponse(), 503, "ROUTE_UNAVAILABLE");
        response = exchange -> respondChunked(exchange, 1048576);
        var exact = mvc.perform(get("/api/v1/hosts")).andReturn().getResponse();
        assertEquals(200, exact.getStatus());
        assertEquals(1048576, exact.getContentAsByteArray().length);
    }

    /**
     * 验证指标专属 16 MiB 边界不会扩展到相似但不匹配的路径。
     *
     * @throws Exception MVC 请求或真实上游转发失败
     */
    @Test void metricsResponseHasOnlyItsExactSixteenMiBBudget() throws Exception {
        response = exchange -> respondChunked(exchange, 16777216);
        var exact = mvc.perform(get(METRICS_PATH)).andReturn().getResponse();
        assertEquals(200, exact.getStatus());
        assertEquals(16777216, exact.getContentAsByteArray().length);
        response = exchange -> respondChunked(exchange, 16777217);
        assertFailure(mvc.perform(get(METRICS_PATH)).andReturn().getResponse(), 503, "ROUTE_UNAVAILABLE");
        response = exchange -> respondChunked(exchange, 1048577);
        assertFailure(mvc.perform(get(METRICS_PATH + "/extra")).andReturn().getResponse(), 503, "ROUTE_UNAVAILABLE");
    }

    /** 验证指标预算复用正 BIGINT 身份边界，旧 UUID 和非规范文本不会获得额外额度。 */
    @Test void metricsBudgetRequiresCanonicalSnowflakeIdentity() {
        for (String id : List.of("1", "9007199254740993", "9223372036854775807")) {
            assertEquals(16777216, BoundedGatewayRequestFactory.maximumResponse(
                    URI.create("https://localhost/api/v1/hosts/" + id + "/metrics/query")), id);
        }
        for (String id : List.of("", "0", "01", "-1", "+1", "1.0", "9223372036854775808",
                "10000000000000000000", "11111111-1111-4111-8111-111111111111", "1/extra")) {
            assertEquals(1048576, BoundedGatewayRequestFactory.maximumResponse(
                    URI.create("https://localhost/api/v1/hosts/" + id + "/metrics/query")), id);
        }
        assertEquals(1048576, BoundedGatewayRequestFactory.maximumResponse(
                URI.create("https://localhost/api/v1/hosts/metrics/query")));
    }

    /**
     * HEAD 的 Content-Length 描述资源表示，普通无正文 304 也应保留其状态。
     *
     * @throws Exception MVC 请求或真实上游转发失败
     */
    @Test void headRepresentationLengthAndEmptyNotModifiedRemainBodyless() throws Exception {
        response = exchange -> {
            exchange.getResponseHeaders().set("Content-Length", "2097152");
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        };
        var headReply = mvc.perform(head("/api/v1/hosts")).andReturn().getResponse();
        assertEquals(200, headReply.getStatus());
        assertEquals(0, headReply.getContentAsByteArray().length);
        response = exchange -> {
            exchange.sendResponseHeaders(304, -1);
            exchange.close();
        };
        var notModified = mvc.perform(get("/api/v1/hosts")).andReturn().getResponse();
        assertEquals(304, notModified.getStatus());
        assertEquals(0, notModified.getContentAsByteArray().length);
    }

    /**
     * GET 和 HEAD 保持忽略浏览器正文的既有合同，官方工厂不能向上游声明被忽略的长度。
     *
     * @throws Exception MVC 请求或真实上游转发失败
     */
    @Test void getAndHeadIgnoreIncomingBodiesWithoutDeclaringTheirLength() throws Exception {
        assertEquals(200, mvc.perform(get("/api/v1/hosts").content("ignored")).andReturn().getResponse().getStatus());
        assertEquals(0, captured.body().length);
        assertNull(captured.headers().getFirst("Content-Length"));
        response = exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        };
        assertEquals(200, mvc.perform(head("/api/v1/hosts").content("ignored")).andReturn().getResponse().getStatus());
        assertEquals(0, captured.body().length);
        assertNull(captured.headers().getFirst("Content-Length"));
    }

    /**
     * 迁移原 platform 夹具回归，并覆盖恰好 256 KiB 及固定 JSON 响应合同。
     *
     * @throws Exception MVC 请求或真实上游转发失败
     */
    @Test void diagnosticFixtureKeepsItsOwnBudgetAndTraceWithoutCookies() throws Exception {
        response = exchange -> respondChunked(exchange, 262145);
        assertFailure(mvc.perform(post("/foundation/ai/diagnose").content("{}")).andReturn().getResponse(), 503, "ROUTE_UNAVAILABLE");
        response = exchange -> respondChunked(exchange, 262144);
        var exact = mvc.perform(post("/foundation/ai/diagnose").content("{}").header("Cookie", "must-not-forward"))
                .andReturn().getResponse();
        assertEquals(200, exact.getStatus());
        assertEquals(262144, exact.getContentAsByteArray().length);
        assertEquals("application/json", exact.getContentType());
        assertNull(captured.headers().getFirst("Cookie"));
        assertNull(captured.headers().getFirst("X-Lisops-Service-Token"));
        assertEquals(exact.getHeader("traceparent"), captured.headers().getFirst("traceparent"));
    }

    /**
     * 验证成功响应头之后持续输出的真实慢正文仍在普通五秒总期限取消。
     *
     * @throws Exception MVC 请求或真实上游转发失败
     */
    @Test void ordinaryDeadlineIncludesSlowBodyAfterSuccessfulHeaders() throws Exception {
        AtomicInteger chunks = new AtomicInteger();
        response = exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var body = exchange.getResponseBody()) {
                for (int sequence = 0; sequence < 100; sequence++) {
                    body.write('x'); body.flush(); chunks.incrementAndGet(); Thread.sleep(100);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException cancelled) {
                // 真实客户端总期限取消后，服务端继续写入会收到关闭连接错误。
            } finally { exchange.close(); }
        };
        long started = System.nanoTime();
        assertFailure(mvc.perform(get("/api/v1/hosts")).andReturn().getResponse(), 503, "ROUTE_UNAVAILABLE");
        long elapsed = Duration.ofNanos(System.nanoTime() - started).toMillis();
        assertTrue(chunks.get() >= 10, "the response must have streamed before cancellation");
        assertTrue(elapsed >= 4500 && elapsed < 7000, "the five-second deadline must include the body: " + elapsed);
    }

    /**
     * 验证普通、证据、诊断和合成的不同总期限均来自同一请求工厂。
     */
    @Test void deadlinePoliciesKeepEvidenceAndDiagnosticAllowance() {
        assertEquals(Duration.ofSeconds(5), BoundedGatewayRequestFactory.deadline(URI.create("https://localhost/api/v1/hosts")));
        assertEquals(Duration.ofSeconds(13), BoundedGatewayRequestFactory.deadline(URI.create("https://localhost/api/v1/evidence/one")));
        assertEquals(Duration.ofSeconds(13), BoundedGatewayRequestFactory.deadline(URI.create("https://localhost/api/v1/hosts/one/diagnostic-query")));
        assertEquals(Duration.ofSeconds(3), BoundedGatewayRequestFactory.deadline(URI.create("http://localhost/foundation/ai/diagnose")));
    }

    /**
     * 上游已经接收 GET 后断连时不得自动重放，浏览器只收到固定不可用错误。
     *
     * @throws Exception MVC 请求或真实上游转发失败
     */
    @Test void upstreamDisconnectDoesNotReplayTheRequest() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        response = exchange -> {
            attempts.incrementAndGet();
            exchange.close();
        };
        assertFailure(mvc.perform(get("/api/v1/hosts")).andReturn().getResponse(), 503, "ROUTE_UNAVAILABLE");
        assertEquals(1, attempts.get());
    }

    /**
     * 验证不跟随重定向、发现空值及异常均保持受控的状态和公开错误。
     *
     * @throws Exception MVC 请求或真实上游转发失败
     */
    @Test void redirectsAreNotFollowedAndDiscoveryFailuresAreOpaque() throws Exception {
        response = exchange -> {
            exchange.getResponseHeaders().set("Location", "/would-follow");
            respond(exchange, 302, "redirect".getBytes(StandardCharsets.UTF_8));
        };
        var redirect = mvc.perform(get("/api/v1/hosts")).andReturn().getResponse();
        assertEquals(302, redirect.getStatus());
        assertEquals("/api/v1/hosts", captured.uri().getPath());
        assertNull(redirect.getHeader("Location"));
        when(balancing.choose(anyString())).thenReturn(null);
        assertFailure(mvc.perform(get("/api/v1/hosts")).andReturn().getResponse(), 503, "ROUTE_UNAVAILABLE");
        when(balancing.choose(anyString())).thenThrow(new IllegalStateException("private discovery details"));
        assertFailure(mvc.perform(get("/api/v1/hosts")).andReturn().getResponse(), 503, "ROUTE_UNAVAILABLE");
    }

    /**
     * 验证业务路径集合仍可达，安全链继续拒绝来源、路径别名及生产明文入口。
     *
     * @throws Exception MVC 请求或真实上游转发失败
     */
    @Test void routesRemainBehindTheServletSecurityBoundary() throws Exception {
        for (String group : List.of("auth", "users", "roles", "hosts", "host-groups", "audit-events",
                "agents", "metrics", "alert-rules", "alerts", "notifications", "evidence", "permissions")) {
            assertEquals(200, mvc.perform(get("/api/v1/" + group)).andReturn().getResponse().getStatus(), group);
        }
        clearInvocations(balancing);
        assertFailure(mvc.perform(post("/api/v1/hosts").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andReturn().getResponse(), 403, "BROWSER_REJECTED");
        assertFailure(mvc.perform(get("/api/v1/hosts;alias")).andReturn().getResponse(), 403, "BROWSER_REJECTED");
        verifyNoInteractions(balancing);
        context.close(); meters.close(); configureGateway("foundation-test", false);
        assertFailure(mvc.perform(get("/api/v1/hosts")).andReturn().getResponse(), 403, "BROWSER_REJECTED");
        verifyNoInteractions(balancing);
    }

    /**
     * 验证显式开发 HTTP 模式无法通过发现结果转向非回环目标。
     *
     * @throws Exception MVC 请求失败
     */
    @Test void explicitPlaintextModeRejectsNonLoopbackDiscovery() throws Exception {
        when(balancing.choose(anyString())).thenReturn(new DefaultServiceInstance("remote", "control-plane", "192.0.2.1", 80, false));
        assertFailure(mvc.perform(get("/api/v1/hosts")).andReturn().getResponse(), 503, "ROUTE_UNAVAILABLE");
        assertNull(captured);
    }

    /**
     * 验证合成夹具离开 foundation-test 后不会注册为生产入口。
     *
     * @throws Exception MVC 请求或上下文创建失败
     */
    @Test void diagnosticFixtureIsAbsentOutsideItsTestProfile() throws Exception {
        context.close(); meters.close(); configureGateway("local", true);
        assertEquals(404, mvc.perform(post("/foundation/ai/diagnose").content("{}")).andReturn().getResponse().getStatus());
        verifyNoInteractions(balancing);
        assertNull(captured);
    }

    /**
     * 装配与生产一致的路由、安全过滤器和异常映射；发现只替换为受控本地实例。
     *
     * @param profile 用于验证合成路由启用边界的真实 Spring profile
     * @param localHttp 是否启用显式回环 HTTP 例外
     */
    private void configureGateway(String profile, boolean localHttp) {
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.getEnvironment().setActiveProfiles(profile);
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of("test.local-http", localHttp)));
        context.register(MvcConfiguration.class, GatewayRoutesConfiguration.class, GatewayForwardingHandler.class, ApiExceptionHandler.class, TracingConfiguration.class, TracePropagation.class);
        context.refresh();
        balancing = context.getBean(LoadBalancerClient.class);
        when(balancing.choose(anyString())).thenReturn(new DefaultServiceInstance("local", "control-plane", "127.0.0.1", upstream.getAddress().getPort(), false));
        meters = new SimpleMeterRegistry();
        var runtime = context.getBean(RuntimeProperties.class);
        var security = context.getBean(BrowserSecurityProperties.class);
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(new TraceFilter(runtime, meters, context.getBean(TracePropagation.class)),
                new BrowserBoundaryFilter(security, runtime, context.getBean("handlerExceptionResolver", HandlerExceptionResolver.class))).build();
    }

    /**
     * 创建满足浏览器安全链的 JSON 修改请求。
     *
     * @param path 真实网关业务路径
     * @return 携带精确来源及 JSON 类型的请求构建器
     */
    private static MockHttpServletRequestBuilder mutation(String path) {
        return post(path).header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON);
    }

    /**
     * 验证固定错误信封不会泄露响应字节预算、发现异常或目标地址。
     *
     * @param response MVC 返回的完整响应
     * @param status 期望的公开 HTTP 状态
     * @param code 期望的公开错误码
     * @throws Exception 读取响应文本失败
     */
    private static void assertFailure(org.springframework.mock.web.MockHttpServletResponse response, int status, String code) throws Exception {
        assertEquals(status, response.getStatus());
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertTrue(body.contains("\"code\":\"" + code + "\""), body);
        for (String secret : List.of("1048576", "262144", "16777216", "private discovery", "127.0.0.1")) assertFalse(body.contains(secret), body);
    }

    /**
     * 发送可核对的有限响应，保持调用方指定的状态及正文。
     *
     * @param exchange 真实本地服务端交换
     * @param status 上游状态码
     * @param content 上游原始字节
     * @throws IOException 服务端写入响应失败
     */
    private static void respond(HttpExchange exchange, int status, byte[] content) throws IOException {
        exchange.sendResponseHeaders(status, content.length);
        try (var body = exchange.getResponseBody()) { body.write(content); }
        finally { exchange.close(); }
    }

    /**
     * 故意不声明响应长度，以验证读取中的超限检测。
     *
     * @param exchange 真实本地服务端交换
     * @param size 需要发送的正文长度
     * @throws IOException 服务端写入响应失败
     */
    private static void respondChunked(HttpExchange exchange, int size) throws IOException {
        exchange.sendResponseHeaders(200, 0);
        try (var body = exchange.getResponseBody()) { body.write(new byte[size]); }
        finally { exchange.close(); }
    }

    /**
     * 记录真实上游所见内容，避免仅验证请求构建器而未发生网络转发。
     *
     * @param method 上游实际收到的 HTTP 方法
     * @param uri 上游实际收到的路径和查询参数
     * @param headers 上游实际收到的请求头
     * @param body 上游实际读取的原始正文字节
     */
    private record CapturedRequest(String method, URI uri, com.sun.net.httpserver.Headers headers, byte[] body) {}

    /** 最小真实 MVC 装配，排除与此网关转发回归无关的外部基础设施。 */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class MvcConfiguration {
        /** @return 供真实功能路由使用的官方负载均衡合同 */
        @Bean LoadBalancerClient balancing() { return mock(LoadBalancerClient.class); }
        /** @return 与生产自动配置相同的官方代理属性类型 */
        @Bean GatewayMvcProperties gatewayProperties() { return new GatewayMvcProperties(); }
        /** @return 隔离 test 环境的 API 网关身份 */
        @Bean RuntimeProperties runtime() { return new RuntimeProperties("api-gateway", "gateway-test", "test", new RuntimeProperties.Http("127.0.0.1", 0), null, null); }
        /**
         * @param environment 当前测试的显式 HTTP 开关
         * @return 没有外部凭据的浏览器安全配置
         */
        @Bean BrowserSecurityProperties security(Environment environment) {
            return new BrowserSecurityProperties(List.of(ORIGIN), environment.getProperty("test.local-http", Boolean.class, true),
                    "x".repeat(32), Path.of("."), "key", "key-id");
        }
    }
}
