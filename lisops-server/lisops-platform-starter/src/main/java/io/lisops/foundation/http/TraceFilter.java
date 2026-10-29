package io.lisops.foundation.http;

import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.observability.TracePropagation;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

/** 建立 HTTP 请求追踪上下文，统一响应头、结构化日志和低基数请求指标。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class TraceFilter extends OncePerRequestFilter {
    private static final Logger LOG = LoggerFactory.getLogger(TraceFilter.class);
    private static final Pattern REQUEST_ID = Pattern.compile("[a-zA-Z0-9._-]{1,64}");
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
    private final RuntimeProperties properties;
    private final MeterRegistry registry;
    private final TracePropagation tracing;

    /**
     * 注入服务身份和指标注册表，用于记录请求观测信息。
     *
     * @param properties 当前服务角色、实例和运行边界配置
     * @param registry 记录应用计数、耗时和连接数量的指标注册表
     * @param tracing 使用唯一 SDK 的真实跨度与标准传播边界
     */
    public TraceFilter(RuntimeProperties properties, MeterRegistry registry, TracePropagation tracing) {
        this.properties = properties;
        this.registry = registry;
        this.tracing = tracing;
    }

    /**
     * 绑定链路信息后执行请求，无论成功失败均记录结果并清理线程上下文。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @param response 写入状态、Cookie 或安全响应头的 Servlet 响应
     * @param chain 完成本层校验后应继续执行的 Servlet 过滤链
     * @throws ServletException 后续 Servlet 过滤链执行失败
     * @throws IOException 网络、请求正文或受控资源读取失败
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Span span = tracing.serverSpan(method(request), request.getHeader("traceparent"), request.getHeader("X-Trace-Id"));
        try (Scope ignored = span.makeCurrent()) {
            long started = System.nanoTime();
            try {
                attach(tracing.requestContext(span, requestId(request)), response);
                chain.doFilter(request, response);
            }
            catch (IOException | ServletException | RuntimeException failure) {
                span.setStatus(StatusCode.ERROR);
                throw failure;
            } finally {
                try { completeRequest(request, response, started, span); }
                finally { RequestContext.clear(); MDC.clear(); span.end(); }
            }
        }
    }

    /**
     * 请求标识独立于 trace ID，沿用已有安全格式及替换策略。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @return 已验证的请求标识，非法或缺失时生成新标识
     */
    private static String requestId(HttpServletRequest request) {
        String requestId = request.getHeader("X-Request-Id");
        return requestId != null && REQUEST_ID.matcher(requestId).matches() ? requestId : identifier();
    }

    /**
     * 以路由模板结束跨度属性与既有指标，不记录原始 URL 或异常正文。
     *
     * @param request 已完成路由的 Servlet 请求
     * @param response 已记录状态的 Servlet 响应
     * @param started 请求开始时的纳秒时钟
     * @param span 本次必须结束的真实服务端跨度
     */
    private void completeRequest(HttpServletRequest request, HttpServletResponse response, long started, Span span) {
        span.updateName(method(request) + " " + route(request));
        span.setAttribute("http.request.method", method(request));
        span.setAttribute("http.route", route(request));
        span.setAttribute("http.response.status_code", response.getStatus());
        if (response.getStatus() >= 500) span.setStatus(StatusCode.ERROR);
        recordRequest(request, response, System.nanoTime() - started);
    }

    /**
     * @param request 原始 Servlet 请求
     * @return 只保留固定已知方法，防止未知方法扩张指标和跨度名称
     */
    private static String method(HttpServletRequest request) { return METHODS.contains(request.getMethod()) ? request.getMethod() : "OTHER"; }

    /**
     * 请求标识沿用原规则；trace/span 标识只由 SDK 创建。
     *
     * @return 新生成的无分隔符 32 位十六进制 UUID 文本
     */
    private static String identifier() { return UUID.randomUUID().toString().replace("-", ""); }

    /**
     * 同时绑定业务上下文、MDC 和响应追踪头，确保链路一致。
     *
     * @param context 当前调用的请求和 W3C 链路上下文
     * @param response 写入状态、Cookie 或安全响应头的 Servlet 响应
     */
    private static void attach(RequestContext context, HttpServletResponse response) {
        RequestContext.attach(context);
        MDC.put("requestId", context.requestId());
        MDC.put("traceId", context.traceId());
        MDC.put("spanId", context.spanId());
        response.setHeader("X-Request-Id", context.requestId());
        response.setHeader("X-Trace-Id", context.traceId());
        response.setHeader("traceparent", context.traceparent());
    }

    /**
     * 跳过管理探测路径，以路由模板和固定状态维度记录数量及耗时。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @param response 写入状态、Cookie 或安全响应头的 Servlet 响应
     * @param elapsed 请求从进入过滤器到完成响应的耗时，采用纳秒
     */
    private void recordRequest(HttpServletRequest request, HttpServletResponse response, long elapsed) {
        if (request.getRequestURI().equals("/livez") || request.getRequestURI().equals("/readyz")
                || request.getRequestURI().startsWith("/actuator/") || request.getRequestURI().startsWith("/internal/")) return;
        String route = route(request);
        String method = method(request);
        String outcome = response.getStatus() < 400 ? "success" : "error";
        Tags tags = Tags.of("service", properties.role(), "route", route, "method", method,
                "statusClass", response.getStatus() / 100 + "xx", "outcome", outcome);
        registry.counter("lisops.http.requests", tags).increment();
        registry.timer("lisops.http.duration", tags).record(elapsed, TimeUnit.NANOSECONDS);
        logRequest(outcome, elapsed);
    }

    /**
     * 使用框架匹配的路由模板，避免具体 URL 或查询值产生高基数指标。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @return 框架匹配的路由模板；没有模板时为固定 UNMATCHED
     */
    private static String route(HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return pattern instanceof String template ? template : "UNMATCHED";
    }

    /**
     * 记录固定结构的请求事件，关联字段由 MDC 编码器统一写入。
     *
     * @param outcome 固定的调用结果类别，不包含异常正文或用户输入
     * @param elapsed 请求从进入过滤器到完成响应的耗时，采用纳秒
     */
    private void logRequest(String outcome, long elapsed) {
        // 关联字段由 Logstash 从 MDC 输出，重复添加同名结构化键会被编码器拒绝。
        LOG.atInfo().addKeyValue("timestamp", Instant.now().toString())
                .addKeyValue("service", properties.role()).addKeyValue("serviceVersion", "0.1.0-SNAPSHOT")
                .addKeyValue("environment", properties.environment()).addKeyValue("event", "http_request")
                .addKeyValue("outcome", outcome)
                .addKeyValue("durationMs", elapsed / 1_000_000.0).log("http_request");
    }
}
