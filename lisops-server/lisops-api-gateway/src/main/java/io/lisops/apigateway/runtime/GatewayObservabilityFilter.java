package io.lisops.apigateway.runtime;

import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.RequestContext;
import io.lisops.foundation.observability.TracePropagation;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** 显式传播异步请求身份并记录真实跨度和低基数指标，不在 Netty 线程留下 MDC。 */
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public final class GatewayObservabilityFilter implements WebFilter {
    private static final Logger LOG = LoggerFactory.getLogger(GatewayObservabilityFilter.class);
    private static final Pattern REQUEST_ID = Pattern.compile("[a-zA-Z0-9._-]{1,64}");
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
    private final RuntimeProperties properties;
    private final MeterRegistry registry;
    private final TracePropagation tracing;

    /**
     * 绑定运行身份、官方指标注册表和唯一追踪 SDK。
     *
     * @param properties 当前服务公开身份与环境
     * @param registry 官方指标注册表
     * @param tracing 项目唯一 OpenTelemetry 传播边界
     */
    public GatewayObservabilityFilter(RuntimeProperties properties, MeterRegistry registry, TracePropagation tracing) {
        this.properties = properties;
        this.registry = registry;
        this.tracing = tracing;
    }

    /**
     * 每次订阅独立建立真实跨度，通过 exchange 和 Reactor Context 跨线程传播。
     *
     * @param exchange 当前响应式请求与响应
     * @param chain 后续官方过滤链
     * @return 包含观测终结和资源清理的异步请求
     */
    @Override public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        return Mono.defer(() -> observe(exchange, chain));
    }

    /**
     * 在独立订阅内绑定身份，并为整个官方过滤链登记跨度终结动作。
     *
     * @param exchange 当前请求
     * @param chain 后续过滤链
     * @return 始终终结跨度的异步请求
     */
    private Mono<Void> observe(ServerWebExchange exchange, WebFilterChain chain) {
        var headers = exchange.getRequest().getHeaders();
        Span span = tracing.serverSpan(method(exchange), headers.getFirst("traceparent"), headers.getFirst("X-Trace-Id"));
        RequestContext context = tracing.requestContext(span, requestId(headers.getFirst("X-Request-Id")));
        ReactiveRequestContext.attach(exchange, context);
        long started = System.nanoTime();
        var failureStatus = new AtomicInteger();
        return Mono.defer(() -> chain.filter(exchange))
                .doOnError(failure -> failureStatus.set(GatewayErrorWebExceptionHandler.status(failure)))
                .doFinally(signal -> complete(exchange, span, started, failureStatus.get()))
                .contextWrite(reactorContext -> reactorContext.put(RequestContext.class, context)
                        .put(Context.class, Context.root().with(span)));
    }

    /**
     * 仅沿用格式安全的外部请求标识，其余情况重新生成关联标识。
     *
     * @param supplied 外部请求身份，可能缺失或不合法
     * @return 经过约束的请求身份
     */
    static String requestId(String supplied) {
        return supplied != null && REQUEST_ID.matcher(supplied).matches()
                ? supplied : UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 限制方法指标维度，避免外部自定义方法产生无限基数。
     *
     * @param exchange 当前请求
     * @return 固定方法集合中的名称或 OTHER
     */
    static String method(ServerWebExchange exchange) {
        String method = exchange.getRequest().getMethod().name();
        return METHODS.contains(method) ? method : "OTHER";
    }

    /**
     * 使用框架模板及受控路由标识归一化观测维度。
     *
     * @param exchange 当前请求
     * @return 框架路由模板或固定路由身份，绝不使用原始 URL
     */
    private static String route(ServerWebExchange exchange) {
        Object pattern = exchange.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (pattern != null) return pattern.toString();
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        if (route == null) return "UNMATCHED";
        return route.getId().equals("foundation-diagnostic") ? "/foundation/ai/diagnose" : route.getId();
    }

    /**
     * 使用实际响应或同一异常分类结果记录终态，并始终结束真实跨度。
     *
     * @param exchange 已执行的请求
     * @param span 必须结束的真实跨度
     * @param started 请求开始的单调时钟
     * @param failureStatus 过滤链失败时的固定状态，成功时为零
     */
    private void complete(ServerWebExchange exchange, Span span, long started, int failureStatus) {
        HttpStatusCode responseStatus = exchange.getResponse().getStatusCode();
        int status = failureStatus != 0 ? failureStatus : responseStatus == null ? 200 : responseStatus.value();
        try {
            span.updateName(method(exchange) + " " + route(exchange));
            span.setAttribute("http.request.method", method(exchange));
            span.setAttribute("http.route", route(exchange));
            span.setAttribute("http.response.status_code", status);
            if (status >= 500) span.setStatus(StatusCode.ERROR);
            recordRequest(exchange, ReactiveRequestContext.current(exchange), System.nanoTime() - started, status);
        } finally { span.end(); }
    }

    /**
     * 排除管理探测后记录低基数请求指标和显式追踪日志。
     *
     * @param exchange 已执行的请求
     * @param context 当前请求身份
     * @param elapsed 请求执行纳秒数
     * @param status 公开 HTTP 结果状态
     */
    private void recordRequest(ServerWebExchange exchange, RequestContext context, long elapsed, int status) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (path.equals("/livez") || path.equals("/readyz") || path.startsWith("/actuator/") || path.startsWith("/internal/")) return;
        String outcome = status < 400 ? "success" : "error";
        Tags tags = Tags.of("service", properties.role(), "route", route(exchange), "method", method(exchange),
                "statusClass", status / 100 + "xx", "outcome", outcome);
        registry.counter("lisops.http.requests", tags).increment();
        registry.timer("lisops.http.duration", tags).record(elapsed, TimeUnit.NANOSECONDS);
        LOG.atInfo().addKeyValue("timestamp", Instant.now().toString()).addKeyValue("service", properties.role())
                .addKeyValue("serviceVersion", "0.1.0-SNAPSHOT").addKeyValue("environment", properties.environment())
                .addKeyValue("event", "http_request").addKeyValue("requestId", context.requestId())
                .addKeyValue("traceId", context.traceId()).addKeyValue("spanId", context.spanId())
                .addKeyValue("outcome", outcome).addKeyValue("durationMs", elapsed / 1_000_000.0).log("http_request");
    }
}
