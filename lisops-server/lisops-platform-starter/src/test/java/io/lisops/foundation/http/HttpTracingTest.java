package io.lisops.foundation.http;

import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.observability.TracePropagation;
import io.lisops.foundation.observability.TracingTestSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;
import static org.junit.jupiter.api.Assertions.*;

/** 以真实 SDK 验证 HTTP 父子关系、旧头回退、采样和并发资源清理。 */
class HttpTracingTest {
    private static final String TRACE = "1234567890abcdef1234567890abcdef";
    private static final String REMOTE_SPAN = "234567890abcdef1";
    private static final String LEGACY = "abcdef1234567890abcdef1234567890";
    private final InMemorySpanExporter exporter = InMemorySpanExporter.create();
    private final OpenTelemetrySdk telemetry = TracingTestSupport.sdk(SimpleSpanProcessor.create(exporter));
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final TraceFilter filter = new TraceFilter(new RuntimeProperties("control-plane", "http-tracing", "test",
            null, null, null), registry, new TracePropagation(telemetry));

    /** 释放隔离 SDK 和指标注册表，不保留全局追踪实例。 */
    @AfterEach void closeResources() { telemetry.close(); registry.close(); }

    /**
     * 合法 W3C 头优先，业务上下文、MDC、响应与实际导出跨度必须一致。
     *
     * @throws Exception 模拟 HTTP 过滤链失败
     */
    @Test void realServerSpanRetainsRemoteParentAndPublishesConsistentIdentity() throws Exception {
        var request = request("00-" + TRACE + "-" + REMOTE_SPAN + "-01", LEGACY);
        request.addHeader("X-Request-Id", "request-123");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (incoming, outgoing) -> {
            var context = RequestContext.current();
            assertEquals(TRACE, context.traceId());
            assertEquals(Span.current().getSpanContext().getSpanId(), context.spanId());
            assertNotEquals(REMOTE_SPAN, context.spanId());
            assertEquals(context.spanId(), MDC.get("spanId"));
            assertEquals(context.traceId(), MDC.get("traceId"));
            assertEquals("request-123", MDC.get("requestId"));
        });
        var span = exporter.getFinishedSpanItems().getFirst();
        assertEquals(SpanKind.SERVER, span.getKind());
        assertEquals(REMOTE_SPAN, span.getParentSpanId());
        assertTrue(span.getParentSpanContext().isRemote());
        assertEquals(TRACE, span.getTraceId());
        assertEquals("GET /hosts/{hostId}", span.getName());
        assertEquals("/hosts/{hostId}", span.getAttributes().get(AttributeKey.stringKey("http.route")));
        assertEquals("00-" + TRACE + "-" + span.getSpanId() + "-01", response.getHeader("traceparent"));
        assertEquals("request-123", response.getHeader("X-Request-Id"));
        assertCleanThread();
    }

    /**
     * 旧合同只接收小写 version 00；缺失、非法、全零均回退合法旧头，不能伪造父跨度。
     *
     * @param incoming 覆盖缺失、空、非法格式、未来版本、大小写和零身份的边界头
     * @throws Exception 模拟 HTTP 过滤链失败
     */
    @ParameterizedTest @NullSource
    @ValueSource(strings = {"", "bad", "01-1234567890abcdef1234567890abcdef-234567890abcdef1-01",
            "00-1234567890ABCDEF1234567890ABCDEF-234567890abcdef1-01",
            "00-00000000000000000000000000000000-234567890abcdef1-01",
            "00-1234567890abcdef1234567890abcdef-0000000000000000-01"})
    void invalidW3cFallsBackToLegacyRoot(String incoming) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request(incoming, LEGACY), response, (ignoredRequest, ignoredResponse) -> {
            assertTrue(Span.current().isRecording());
            assertEquals(LEGACY, RequestContext.current().traceId());
        });
        var span = exporter.getFinishedSpanItems().getFirst();
        assertEquals(LEGACY, span.getTraceId());
        assertFalse(span.getParentSpanContext().isValid());
        assertEquals(LEGACY, response.getHeader("X-Trace-Id"));
        assertCleanThread();
    }

    /**
     * 非法旧头生成新的非零 SDK 根标识，同时替换不安全请求标识。
     *
     * @param legacy 覆盖缺失、空、非法、大写和全零旧头
     * @throws Exception 模拟 HTTP 过滤链失败
     */
    @ParameterizedTest @NullSource
    @ValueSource(strings = {"", "bad\ntrace", "ABCDEF1234567890ABCDEF1234567890", "00000000000000000000000000000000"})
    void invalidLegacyAndRequestIdsAreReplaced(String legacy) throws Exception {
        var request = request(null, legacy);
        request.addHeader("X-Request-Id", "r".repeat(65));
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (ignoredRequest, ignoredResponse) -> {});
        var span = exporter.getFinishedSpanItems().getFirst();
        assertTrue(span.getSpanContext().isValid());
        assertFalse(span.getParentSpanContext().isValid());
        assertEquals(span.getTraceId(), response.getHeader("X-Trace-Id"));
        assertTrue(response.getHeader("X-Request-Id").matches("[0-9a-f]{32}"));
        assertCleanThread();
    }

    /**
     * 合法采样标志由官方传播器解析，不能误回退旧标识。
     *
     * @param flags 包含采样位及保留位的合法两位十六进制标志
     * @throws Exception 模拟 HTTP 过滤链失败
     */
    @ParameterizedTest @ValueSource(strings = {"01", "03", "ff"})
    void standardPropagationAcceptsLegalFlags(String flags) throws Exception {
        filter.doFilter(request("00-" + TRACE + "-" + REMOTE_SPAN + "-" + flags, LEGACY),
                new MockHttpServletResponse(), (ignoredRequest, ignoredResponse) -> {
                    assertEquals(TRACE, RequestContext.current().traceId());
                    assertTrue(Span.current().getSpanContext().isSampled());
                });
        assertEquals(REMOTE_SPAN, exporter.getFinishedSpanItems().getFirst().getParentSpanId());
        assertCleanThread();
    }

    /**
     * 未采样父链路保留身份与传播头，遵守 SDK 默认父采样决策而不伪造导出记录。
     *
     * @throws Exception 模拟 HTTP 过滤链失败
     */
    @Test void unsampledParentRetainsIdentityWithoutExportingRecordingSpan() throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request("00-" + TRACE + "-" + REMOTE_SPAN + "-00", LEGACY), response,
                (ignoredRequest, ignoredResponse) -> {
                    assertTrue(Span.current().getSpanContext().isValid());
                    assertFalse(Span.current().isRecording());
                    assertEquals(TRACE, RequestContext.current().traceId());
                });
        assertTrue(exporter.getFinishedSpanItems().isEmpty());
        assertTrue(response.getHeader("traceparent").endsWith("-00"));
        assertCleanThread();
    }

    /**
     * 异常必须原样传播，HTTP span 结束且恢复调用前 SDK scope，不记录异常敏感正文。
     *
     * @throws Exception 模拟 HTTP 过滤链失败
     */
    @Test void exceptionEndsSpanAndRestoresPreviousSdkScope() throws Exception {
        var outer = telemetry.getTracer("test").spanBuilder("caller").startSpan();
        try (var scope = outer.makeCurrent()) {
            var failure = new IOException("synthetic-secret");
            assertSame(failure, assertThrows(IOException.class, () -> filter.doFilter(request(null, LEGACY),
                    new MockHttpServletResponse(), (ignoredRequest, ignoredResponse) -> { throw failure; })));
            assertEquals(outer.getSpanContext(), Span.current().getSpanContext());
            assertNull(RequestContext.current());
            assertNull(MDC.get("traceId"));
            var span = exporter.getFinishedSpanItems().getFirst();
            assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
            assertTrue(span.getEvents().isEmpty());
            assertFalse(span.getAttributes().toString().contains("synthetic-secret"));
        } finally { outer.end(); }
        assertCleanThread();
    }

    /**
     * 由 MVC 处理后的 500 同样结束为错误跨度，只记录受限状态和路由。
     *
     * @throws Exception 模拟 HTTP 过滤链失败
     */
    @Test void handledServerFailureMarksSpanAsError() throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request(null, null), response, (ignoredRequest, ignoredResponse) -> response.setStatus(500));
        var span = exporter.getFinishedSpanItems().getFirst();
        assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
        assertEquals(500L, span.getAttributes().get(AttributeKey.longKey("http.response.status_code")));
        assertCleanThread();
    }

    /**
     * 两个同时创建的旧头根跨度不能共享 ContextKey、MDC 或业务线程上下文。
     *
     * @throws Exception 工作线程、过滤链或有界等待失败
     */
    @Test void simultaneousLegacyRootsRemainIsolated() throws Exception {
        var entered = new CountDownLatch(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> concurrentRequest(TRACE, entered));
            var second = executor.submit(() -> concurrentRequest(LEGACY, entered));
            assertEquals(TRACE, first.get(3, TimeUnit.SECONDS));
            assertEquals(LEGACY, second.get(3, TimeUnit.SECONDS));
        }
        assertEquals(2, exporter.getFinishedSpanItems().size());
        assertTrue(exporter.getFinishedSpanItems().stream().noneMatch(span -> span.getParentSpanContext().isValid()));
        assertCleanThread();
    }

    /**
     * @param traceId 当前线程唯一旧标识
     * @param entered 保证两个线程同时处于过滤链中的屏障
     * @return 当前请求响应的真实 SDK 链路标识
     * @throws Exception 过滤链或有界屏障等待失败
     */
    private String concurrentRequest(String traceId, CountDownLatch entered) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request(null, traceId), response, (ignoredRequest, ignoredResponse) -> {
            entered.countDown();
            try { assertTrue(entered.await(2, TimeUnit.SECONDS)); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IOException(failure); }
            assertEquals(traceId, Span.current().getSpanContext().getTraceId());
            assertEquals(traceId, RequestContext.current().traceId());
            assertEquals(traceId, MDC.get("traceId"));
        });
        assertCleanThread();
        return response.getHeader("X-Trace-Id");
    }

    /**
     * @param incoming 可缺失的 W3C 追踪头
     * @param legacy 可缺失的旧追踪头
     * @return 已匹配固定路由模板的独立模拟请求
     */
    private static MockHttpServletRequest request(String incoming, String legacy) {
        var request = new MockHttpServletRequest("GET", "/hosts/synthetic");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/hosts/{hostId}");
        if (incoming != null) request.addHeader("traceparent", incoming);
        if (legacy != null) request.addHeader("X-Trace-Id", legacy);
        return request;
    }

    /** 断言请求线程没有残留业务上下文、日志关联或 SDK 当前跨度。 */
    private static void assertCleanThread() {
        assertNull(RequestContext.current());
        assertNull(MDC.get("requestId"));
        assertNull(MDC.get("traceId"));
        assertNull(MDC.get("spanId"));
        assertFalse(Span.current().getSpanContext().isValid());
    }
}
