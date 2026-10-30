package io.lisops.apigateway.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.apigateway.security.GatewayBrowserBoundaryFilter;
import io.lisops.apigateway.security.GatewayManagementAccessFilter;
import io.lisops.contracts.EntityId;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.health.ReadinessState;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.http.RequestContext;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.observability.TracePropagation;
import io.lisops.foundation.security.BrowserSecurityProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.core.ResolvableType;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 定向验证响应式安全、异步身份和异常观测合同，不依赖本地外部设施。 */
class GatewayRuntimeBoundaryTest {
    private final List<SpanData> endedSpans = new CopyOnWriteArrayList<>();
    private final SdkTracerProvider provider = SdkTracerProvider.builder().addSpanProcessor(new SpanProcessor() {
        /** @param parentContext 已有父上下文 @param span SDK 当前跨度 */
        @Override public void onStart(Context parentContext, ReadWriteSpan span) {}
        /** @return 不需要开始回调 */
        @Override public boolean isStartRequired() { return false; }
        /** @param span 已结束且可以读取的真实跨度 */
        @Override public void onEnd(ReadableSpan span) { endedSpans.add(span.toSpanData()); }
        /** @return 需要捕获跨度结束来验证生命周期 */
        @Override public boolean isEndRequired() { return true; }
    }).build();
    private final OpenTelemetrySdk telemetry = OpenTelemetrySdk.builder().setTracerProvider(provider)
            .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance())).build();
    private final TracePropagation tracing = new TracePropagation(telemetry);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final RuntimeProperties runtime = new RuntimeProperties("api-gateway", "runtime-test", "test",
            new RuntimeProperties.Http("127.0.0.1", 18081), null, null);
    private final GatewayObservabilityFilter observation = new GatewayObservabilityFilter(runtime, meters, tracing);
    private final GatewayErrorWebExceptionHandler errors = new GatewayErrorWebExceptionHandler(new ObjectMapper(), tracing);
    private final BrowserSecurityProperties browser = new BrowserSecurityProperties(List.of("http://127.0.0.1:18081"),
            true, UUID.randomUUID().toString(), Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath(), "test-public-key", "test-key");

    /** 关闭本测试拥有的 SDK 和指标注册表。 */
    @AfterEach void close() { telemetry.close(); meters.close(); }

    /** Reactor 切换及并行请求必须保持自身身份，且不在工作线程绑定 Servlet ThreadLocal。 */
    @Test void concurrentSchedulerSwitchKeepsExplicitRequestIdentity() {
        Flux.range(0, 12).flatMap(index -> {
            var exchange = exchange("/api/v1/hosts", "concurrent-" + index);
            return observation.filter(exchange, current -> Mono.deferContextual(context -> {
                assertThat(RequestContext.current()).isNull();
                RequestContext request = ReactiveRequestContext.current(current);
                assertThat(request.requestId()).isEqualTo("concurrent-" + index);
                assertThat(context.get(RequestContext.class)).isSameAs(request);
                assertThat(request.traceId()).matches("[0-9a-f]{32}").isNotEqualTo("0".repeat(32));
                return Mono.delay(Duration.ofMillis(5)).then();
            }).subscribeOn(Schedulers.boundedElastic()));
        }).then().block(Duration.ofSeconds(5));
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertThat(endedSpans).hasSize(12));
        assertThat(endedSpans.stream().map(SpanData::getTraceId).distinct()).hasSize(12);
    }

    /** 来源拒绝发生在控制器前，观测状态仍必须是 403，不能误计为 200。 */
    @Test void rejectedOriginProduces403SpanAndMetric() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/hosts")
                .header("Origin", "http://unapproved.invalid").header("X-Request-Id", "origin-denied"));
        var boundary = new GatewayBrowserBoundaryFilter(browser, runtime);
        execute(exchange, current -> boundary.filter(current, ignored -> Mono.error(new AssertionError("must not route"))));
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("BROWSER_REJECTED", "origin-denied");
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertThat(endedSpans).hasSize(1));
        assertThat(endedSpans.getFirst().getAttributes().get(AttributeKey.longKey("http.response.status_code"))).isEqualTo(403);
        assertThat(meters.get("lisops.http.requests").tag("statusClass", "4xx").counter().count()).isEqualTo(1);
    }

    /** 缺失预检方法是受控边界拒绝，不能因空值成为内部错误。 */
    @Test void missingPreflightMethodRemainsControlledRejection() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.options("/api/v1/hosts")
                .header("Origin", "http://127.0.0.1:18081"));
        var boundary = new GatewayBrowserBoundaryFilter(browser, runtime);
        execute(exchange, current -> boundary.filter(current, ignored -> Mono.empty()));
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("BROWSER_REJECTED");
    }

    /** 上游已设置成功响应头但尚未提交时，失败必须重建错误信封并移除下载及 Cookie 头。 */
    @Test void precommitFailureClearsUpstreamStatusAndEntityHeaders() {
        var exchange = exchange("/api/v1/evidence/download", "upstream-failed");
        execute(exchange, current -> {
            current.getResponse().setStatusCode(HttpStatus.OK);
            var headers = current.getResponse().getHeaders();
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
            headers.set("Set-Cookie", "upstream-secret=never-return");
            headers.set("Content-Disposition", "attachment; filename=private.bin");
            headers.set("Content-Encoding", "gzip");
            return Mono.error(new ApiException("ROUTE_UNAVAILABLE", "目标服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE));
        });
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(exchange.getResponse().getHeaders()).doesNotContainKeys("Set-Cookie", "Content-Disposition", "Content-Encoding");
        assertThat(exchange.getResponse().getHeaders().getFirst("X-Request-Id")).isEqualTo("upstream-failed");
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("ROUTE_UNAVAILABLE").doesNotContain("never-return");
    }

    /** 框架早于过滤器失败时仍创建真实跨度及统一身份，且完整结束本处理器拥有的跨度。 */
    @Test void frameworkEarlyFailureInitializesAndEndsRealTrace() {
        var exchange = exchange("/missing", "early-missing");
        errors.handle(exchange, new ResponseStatusException(HttpStatus.NOT_FOUND, "private-path-fragment"))
                .block(Duration.ofSeconds(3));
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("NOT_FOUND", "early-missing").doesNotContain("private-path-fragment");
        assertThat(ReactiveRequestContext.current(exchange).traceId()).matches("[0-9a-f]{32}").isNotEqualTo("0".repeat(32));
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> assertThat(endedSpans).hasSize(1));
    }

    /** 内部诊断依旧需要独立身份，并排除管理请求指标以控制基数。 */
    @Test void diagnosticBoundaryRemains401AndExcludedFromRequestMetrics() {
        var dependencies = new DependencyProperties(null, null, null, null, null, UUID.randomUUID().toString());
        var management = new GatewayManagementAccessFilter(dependencies);
        var exchange = exchange("/internal/diagnostics", "diagnostic-denied");
        execute(exchange, current -> management.filter(current, ignored -> Mono.error(new AssertionError("must not diagnose"))));
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("UNAUTHENTICATED", "diagnostic-denied");
        assertThat(meters.find("lisops.http.requests").counter()).isNull();
    }

    /** 官方 Nacos 诊断可能阻塞，必须从模拟 Netty 非阻塞线程切换到 boundedElastic。 */
    @Test void diagnosticSupplierRunsOutsideEventLoop() throws Exception {
        var calledThread = new AtomicReference<String>();
        Supplier<String> diagnostic = () -> {
            assertThat(Schedulers.isInNonBlockingThread()).isFalse();
            calledThread.set(Thread.currentThread().getName());
            return "GRPC_UNAVAILABLE";
        };
        var beans = new DefaultListableBeanFactory();
        var diagnosticType = ResolvableType.forClassWithGenerics(Supplier.class, String.class);
        var diagnosticBean = new RootBeanDefinition(Supplier.class);
        // Lambda 的运行类型不保留 Supplier<String>，显式登记泛型合同以对应真实 @Bean 方法元数据。
        diagnosticBean.setTargetType(diagnosticType);
        diagnosticBean.setInstanceSupplier(() -> diagnostic);
        beans.registerBeanDefinition("registryFailureCode", diagnosticBean);
        var readiness = mock(ReadinessState.class);
        when(readiness.diagnosticStates()).thenReturn(Map.of("registry", "DOWN"));
        var controller = new GatewayRuntimeController(runtime, readiness,
                beans.getBeanProvider(diagnosticType));
        var exchange = exchange("/internal/diagnostics", "diagnostic-thread");
        var eventLoop = Schedulers.newSingle("reactor-http-probe");
        try {
            observation.filter(exchange, current -> controller.diagnostics(current).doOnNext(response ->
                    assertThat(response.requestId()).isEqualTo("diagnostic-thread")).then())
                    .subscribeOn(eventLoop).block(Duration.ofSeconds(3));
            assertThat(calledThread.get()).startsWith("boundedElastic-");
        } finally { eventLoop.dispose(); }
    }

    /** 响应式装配移除 MVC 后仍注册原 EntityId 模块，不允许 JSON 数值丢失主键精度。 */
    @Test void reactiveConfigurationKeepsEntityIdAsJsonString() throws Exception {
        var json = new ObjectMapper().registerModule(new ReactiveGatewayConfiguration().entityIdJsonModule());
        assertThat(json.writeValueAsString(EntityId.parse("9007199254740993"))).isEqualTo("\"9007199254740993\"");
        assertThatThrownBy(() -> json.readValue("9007199254740993", EntityId.class)).isInstanceOf(com.fasterxml.jackson.databind.JsonMappingException.class);
    }

    /**
     * @param path 测试路径
     * @param requestId 当前测试的请求身份
     * @return 带独立请求身份的响应式交换
     */
    private static MockServerWebExchange exchange(String path, String requestId) {
        return MockServerWebExchange.from(MockServerHttpRequest.get(path).header("X-Request-Id", requestId));
    }

    /**
     * @param exchange 当前测试请求
     * @param chain 待验证的边界链
     */
    private void execute(MockServerWebExchange exchange, WebFilterChain chain) {
        exchange.getAttributes().put(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/v1/hosts");
        observation.filter(exchange, chain).onErrorResume(failure -> errors.handle(exchange, failure))
                .block(Duration.ofSeconds(3));
    }
}
