package io.lisops.foundation.http;

import io.lisops.foundation.config.RuntimeProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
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
    private static final Pattern TRACEPARENT = Pattern.compile("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}");
    private static final Pattern TRACE_ID = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern REQUEST_ID = Pattern.compile("[a-zA-Z0-9._-]{1,64}");
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
    private final RuntimeProperties properties;
    private final MeterRegistry registry;

    /**
     * 注入服务身份和指标注册表，用于记录请求观测信息。
     *
     * @param properties 当前服务角色、实例和运行边界配置
     * @param registry 记录应用计数、耗时和连接数量的指标注册表
     */
    public TraceFilter(RuntimeProperties properties, MeterRegistry registry) {
        this.properties = properties;
        this.registry = registry;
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
        RequestContext context = requestContext(request);
        attach(context, response);
        long started = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            recordRequest(request, response, System.nanoTime() - started);
            RequestContext.clear();
            MDC.clear();
        }
    }

    /**
     * 优先采纳合法 W3C 追踪头，生成新服务端跨度并规范化请求标识。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @return 带安全请求标识、有效链路标识及新服务端跨度的请求上下文
     */
    private static RequestContext requestContext(HttpServletRequest request) {
        String incoming = request.getHeader("traceparent");
        String traceId = compatibleTraceId(request.getHeader("X-Trace-Id"));
        String flags = "01";
        if (incoming != null && TRACEPARENT.matcher(incoming).matches()
                && !incoming.substring(3, 35).equals("0".repeat(32))
                && !incoming.substring(36, 52).equals("0".repeat(16))) {
            traceId = incoming.substring(3, 35);
            flags = incoming.substring(53);
        }
        String spanId = identifier().substring(0, 16);
        String requestId = request.getHeader("X-Request-Id");
        if (requestId == null || !REQUEST_ID.matcher(requestId).matches()) requestId = identifier();
        return new RequestContext(requestId, traceId, spanId, "00-" + traceId + "-" + spanId + "-" + flags);
    }

    /**
     * 仅复用合法且非全零的链路标识，其余情况生成新值。
     *
     * @param incoming 可能缺失或格式不合法的 X-Trace-Id 头值
     * @return 合法且非全零的传入链路标识，否则为新生成标识
     */
    private static String compatibleTraceId(String incoming) {
        return incoming != null && TRACE_ID.matcher(incoming).matches() && !incoming.equals("0".repeat(32))
                ? incoming : identifier();
    }

    /**
     * 生成不带分隔符的随机十六进制标识，供请求与链路使用。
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
        String method = METHODS.contains(request.getMethod()) ? request.getMethod() : "OTHER";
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
