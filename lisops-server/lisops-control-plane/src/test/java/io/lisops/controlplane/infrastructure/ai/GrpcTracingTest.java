package io.lisops.controlplane.infrastructure.ai;

import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import io.lisops.contracts.ai.v1.DiagnoseRequest;
import io.lisops.contracts.ai.v1.DiagnosisConclusion;
import io.lisops.contracts.ai.v1.DiagnosisEvent;
import io.lisops.contracts.ai.v1.DiagnosisServiceGrpc;
import io.lisops.contracts.ai.v1.HealthRequest;
import io.lisops.contracts.ai.v1.HealthResponse;
import io.lisops.contracts.ai.v1.Terminal;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.RequestContext;
import io.lisops.foundation.http.TraceFilter;
import io.lisops.foundation.observability.TracePropagation;
import io.lisops.foundation.observability.TracingTestSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.instrumentation.grpc.v1_6.GrpcTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.jupiter.api.Assertions.*;

/** 在真实本地 Netty RPC 上验证官方 instrumentation 的传播、异步取消和期限结束。 */
class GrpcTracingTest {
    private static final String TRACE = "1234567890abcdef1234567890abcdef";
    private static final Metadata.Key<String> TRACEPARENT = Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> REQUEST_ID = Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER);
    private final InMemorySpanExporter exporter = InMemorySpanExporter.create();
    private final OpenTelemetrySdk telemetry = TracingTestSupport.sdk(SimpleSpanProcessor.create(exporter));
    private final TracePropagation tracing = new TracePropagation(telemetry);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final List<AiDiagnosticClient> clients = new ArrayList<>();
    private final BlockingQueue<MetadataSnapshot> received = new LinkedBlockingQueue<>();
    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch cancelled = new CountDownLatch(1);
    private Server server;

    /**
     * 使用官方服务端拦截器接收客户端真实注入头，不连接任何外部服务。
     *
     * @throws Exception 本地测试端口或 Netty 服务启动失败
     */
    @BeforeEach void startServer() throws Exception {
        server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(ServerInterceptors.intercept(new FixtureService(),
                        GrpcTelemetry.create(telemetry).newServerInterceptor(), new MetadataCapture())).build().start();
    }

    /**
     * 关闭全部本地通道、服务及追踪资源，防止网络线程跨测试残留。
     *
     * @throws Exception 本地服务未能在有限时间内终止
     */
    @AfterEach void closeResources() throws Exception {
        clients.forEach(AiDiagnosticClient::close);
        if (server != null) assertTrue(server.shutdownNow().awaitTermination(3, TimeUnit.SECONDS));
        telemetry.close();
        registry.close();
    }

    /**
     * 实际 HTTP 请求建立服务端跨度，RPC 客户端与服务端应依次成为其真实子节点。
     *
     * @throws Exception HTTP 过滤链或有界 span 等待失败
     */
    @Test void httpAndGrpcUseOneSdkAndThreeDistinctRealSpans() throws Exception {
        var client = client(Duration.ofSeconds(2));
        var runtime = new RuntimeProperties("control-plane", "rpc-tracing", "test", null, null, null);
        var request = new MockHttpServletRequest("POST", "/diagnose");
        request.addHeader("X-Trace-Id", TRACE);
        request.addHeader("X-Request-Id", "rpc-from-http");
        var response = new MockHttpServletResponse();
        new TraceFilter(runtime, registry, tracing).doFilter(request, response, (incoming, outgoing) -> {
            var context = RequestContext.current();
            assertEquals(2, client.diagnose(SyntheticDiagnosticController.syntheticRequest("CPU", TRACE), context).size());
            assertEquals(context.spanId(), Span.current().getSpanContext().getSpanId());
        });
        var spans = awaitSpans(3);
        var http = spans.stream().filter(span -> span.getName().startsWith("POST ")).findFirst().orElseThrow();
        var rpcClient = onlyClient(spans);
        var rpcServer = spans.stream().filter(span -> span.getKind() == SpanKind.SERVER && span != http).findFirst().orElseThrow();
        assertEquals(http.getSpanId(), rpcClient.getParentSpanId());
        assertEquals(rpcClient.getSpanId(), rpcServer.getParentSpanId());
        assertNotEquals(http.getSpanId(), rpcClient.getSpanId());
        assertNotEquals(rpcClient.getSpanId(), rpcServer.getSpanId());
        assertTrue(spans.stream().allMatch(span -> span.getTraceId().equals(TRACE)));
        var headers = received.poll(1, TimeUnit.SECONDS);
        assertNotNull(headers);
        assertEquals("00-" + TRACE + "-" + rpcClient.getSpanId() + "-01", headers.traceparent());
        assertEquals("rpc-from-http", headers.requestId());
        assertEquals(1, headers.traceparents());
        assertEquals(1, headers.requestIds());
        assertNull(RequestContext.current());
        assertFalse(Span.current().getSpanContext().isValid());
    }

    /**
     * 跨线程显式上下文必须恢复原请求父节点，不能继承调用线程上无关的当前跨度。
     *
     * @throws Exception 有界 span 等待失败
     */
    @Test void explicitRequestContextDoesNotInheritUnrelatedActiveSpan() throws Exception {
        var parent = tracing.serverSpan("POST", null, TRACE);
        var context = tracing.requestContext(parent, "explicit-request");
        parent.end();
        var unrelated = telemetry.getTracer("test").spanBuilder("unrelated").startSpan();
        try (var scope = unrelated.makeCurrent()) {
            client(Duration.ofSeconds(2)).diagnose(SyntheticDiagnosticController.syntheticRequest("CPU", TRACE), context);
            assertEquals(unrelated.getSpanContext(), Span.current().getSpanContext());
            var rpc = onlyClient(awaitSpans(3));
            assertEquals(context.spanId(), rpc.getParentSpanId());
            assertEquals(TRACE, rpc.getTraceId());
            assertNotEquals(unrelated.getSpanContext().getTraceId(), rpc.getTraceId());
        } finally { unrelated.end(); }
    }

    /**
     * 健康调用各自创建独立 SDK 根跨度，不复用业务请求或固定跨度标识。
     *
     * @throws Exception 有界 span 等待失败
     */
    @Test void healthCallsCreateDistinctSdkRoots() throws Exception {
        var client = client(Duration.ofSeconds(2));
        var unrelated = tracing.serverSpan("GET", null, TRACE);
        try (var scope = unrelated.makeCurrent()) { assertTrue(client.health()); assertTrue(client.health()); }
        finally { unrelated.end(); }
        var health = awaitSpans(5).stream().filter(span -> span.getKind() == SpanKind.CLIENT).toList();
        assertEquals(2, health.size());
        assertTrue(health.stream().noneMatch(span -> span.getParentSpanContext().isValid()));
        assertNotEquals(health.getFirst().getTraceId(), health.getLast().getTraceId());
        assertTrue(health.stream().noneMatch(span -> span.getTraceId().equals(TRACE) || span.getSpanId().equals("1111111111111111")));
        assertFalse(Span.current().getSpanContext().isValid());
    }

    /**
     * 业务父 scope 已结束后，取消仍须终止真实异步客户端跨度并通知服务端清理。
     *
     * @throws Exception 真实 RPC 或有界等待失败
     */
    @Test void cancellationEndsAsyncClientSpanAfterParentScopeCloses() throws Exception {
        var call = heldCall(client(Duration.ofSeconds(3)));
        assertTrue(started.await(1, TimeUnit.SECONDS));
        call.cancel().run();
        var failure = assertThrows(ExecutionException.class, () -> call.completion().get(1, TimeUnit.SECONDS));
        assertEquals("AI_CANCELLED", ((AiDiagnosticException) failure.getCause()).code());
        assertTrue(cancelled.await(1, TimeUnit.SECONDS));
        var span = onlyClient(awaitSpans(3));
        assertEquals(TRACE, span.getTraceId());
        assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
        assertFalse(Span.current().getSpanContext().isValid());
    }

    /**
     * 到期必须保持既有 AI_TIMEOUT 映射，同时完成 SDK span 并释放远端持有请求。
     *
     * @throws Exception 真实 RPC 或有界等待失败
     */
    @Test void deadlineEndsClientSpanAndReleasesServerCall() throws Exception {
        var call = heldCall(client(Duration.ofMillis(350)));
        assertTrue(started.await(1, TimeUnit.SECONDS));
        var failure = assertThrows(ExecutionException.class, () -> call.completion().get(2, TimeUnit.SECONDS));
        assertEquals("AI_TIMEOUT", ((AiDiagnosticException) failure.getCause()).code());
        assertTrue(cancelled.await(1, TimeUnit.SECONDS));
        assertEquals(StatusCode.ERROR, onlyClient(awaitSpans(3)).getStatus().getStatusCode());
        assertFalse(Span.current().getSpanContext().isValid());
    }

    /**
     * @param timeout 本次客户端调用期限
     * @return 由测试统一关闭的真实本地 RPC 客户端
     */
    private AiDiagnosticClient client(Duration timeout) {
        var ai = new RuntimeProperties.Ai(URI.create("http://127.0.0.1:" + server.getPort()), timeout);
        var configuration = new AiDiagnosticClient.ClientConfiguration(ai, "control-plane",
                AiDiagnosticClient.TransportPolicy.LOCAL_LOOPBACK, new GrpcTlsProperties(null, null, null));
        var client = new AiDiagnosticClient(configuration, registry, tracing);
        clients.add(client);
        return client;
    }

    /**
     * @param client 要验证异步生命周期的实际客户端
     * @return 在真实父节点下启动、远端尚未结束的调用
     */
    private AiDiagnosticClient.DiagnosisCall heldCall(AiDiagnosticClient client) {
        var parent = tracing.serverSpan("POST", null, TRACE);
        try (var scope = parent.makeCurrent()) {
            var context = tracing.requestContext(parent, "held-request");
            return client.startDiagnosis(SyntheticDiagnosticController.syntheticRequest("HOLD", TRACE), context,
                    AiDiagnosticClient.Scenario.NORMAL);
        } finally { parent.end(); }
    }

    /**
     * @param expected 必须已经结束的跨度数量
     * @return 有界等待后 SDK 实际发布的不可变快照
     * @throws Exception 等待 SDK 完成回调时被中断
     */
    private List<SpanData> awaitSpans(int expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (exporter.getFinishedSpanItems().size() < expected && System.nanoTime() < deadline) Thread.sleep(5);
        var spans = exporter.getFinishedSpanItems();
        assertEquals(expected, spans.size());
        return spans;
    }

    /**
     * @param spans 当前测试完整的实际 SDK 跨度
     * @return 唯一的客户端跨度，多次或缺失均导致测试失败
     */
    private static SpanData onlyClient(List<SpanData> spans) {
        var clients = spans.stream().filter(span -> span.getKind() == SpanKind.CLIENT).toList();
        assertEquals(1, clients.size());
        return clients.getFirst();
    }

    /**
     * @param traceparent 官方客户端注入的单一 W3C 头
     * @param traceparents 同名 W3C 头数量
     * @param requestId 项目请求标识
     * @param requestIds 同名请求标识数量
     */
    private record MetadataSnapshot(String traceparent, int traceparents, String requestId, int requestIds) {}

    /** 捕获真实线路上的元数据，防止项目旧注入路径与官方传播器各写一份。 */
    private final class MetadataCapture implements ServerInterceptor {
        /**
         * @param call 当前真实服务端调用
         * @param headers 客户端实际传输的元数据
         * @param next 继续服务端拦截链的标准处理器
         * @param <ReqT> 当前 RPC 请求类型
         * @param <RespT> 当前 RPC 响应类型
         * @return 后续实际 RPC 的服务端监听器
         */
        @Override public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
                Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            var traceparents = StreamSupport.stream(headers.getAll(TRACEPARENT).spliterator(), false).toList();
            var requestIds = StreamSupport.stream(headers.getAll(REQUEST_ID).spliterator(), false).toList();
            received.add(new MetadataSnapshot(headers.get(TRACEPARENT), traceparents.size(), headers.get(REQUEST_ID), requestIds.size()));
            return next.startCall(call, headers);
        }
    }

    /** 仅提供测试所需的成功流、持有流和健康响应，不替代生产 AI 服务。 */
    private final class FixtureService extends DiagnosisServiceGrpc.DiagnosisServiceImplBase {
        /**
         * @param request 当前测试诊断身份和场景
         * @param observer 真实服务端响应流，持有场景等待客户端取消或到期
         */
        @Override public void diagnose(DiagnoseRequest request, StreamObserver<DiagnosisEvent> observer) {
            if (request.getCaseType().equals("HOLD")) {
                ((ServerCallStreamObserver<DiagnosisEvent>) observer).setOnCancelHandler(cancelled::countDown);
                started.countDown();
                return;
            }
            observer.onNext(event(request, 1).setConclusion(DiagnosisConclusion.newBuilder()
                    .setSummary("synthetic").setAssessment("FAULT")).build());
            observer.onNext(event(request, 2).setTerminal(Terminal.newBuilder().setOutcome(Terminal.Outcome.SUCCEEDED)
                    .setReasonCode("SYNTHETIC_ONLY")).build());
            observer.onCompleted();
        }

        /**
         * @param request 当前测试健康请求
         * @param observer 真实服务端健康响应流
         */
        @Override public void health(HealthRequest request, StreamObserver<HealthResponse> observer) {
            observer.onNext(HealthResponse.newBuilder().setStatus(HealthResponse.Status.SERVING).build());
            observer.onCompleted();
        }

        /**
         * @param request 当前诊断运行身份
         * @param sequence 需要满足递增合同的测试事件序号
         * @return 保留请求身份且具有有效时间的事件构建器
         */
        private DiagnosisEvent.Builder event(DiagnoseRequest request, int sequence) {
            return DiagnosisEvent.newBuilder().setDiagnosisId(request.getDiagnosisId()).setRunId(request.getRunId())
                    .setTraceId(request.getTraceId()).setSequence(sequence).setEmittedAtUnixMs(System.currentTimeMillis());
        }
    }
}
