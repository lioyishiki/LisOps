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

    public TraceFilter(RuntimeProperties properties, MeterRegistry registry) {
        this.properties = properties;
        this.registry = registry;
    }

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

    private static String compatibleTraceId(String incoming) {
        return incoming != null && TRACE_ID.matcher(incoming).matches() && !incoming.equals("0".repeat(32))
                ? incoming : identifier();
    }

    private static String identifier() { return UUID.randomUUID().toString().replace("-", ""); }

    private static void attach(RequestContext context, HttpServletResponse response) {
        RequestContext.attach(context);
        MDC.put("requestId", context.requestId());
        MDC.put("traceId", context.traceId());
        MDC.put("spanId", context.spanId());
        response.setHeader("X-Request-Id", context.requestId());
        response.setHeader("X-Trace-Id", context.traceId());
        response.setHeader("traceparent", context.traceparent());
    }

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

    private static String route(HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return pattern instanceof String template ? template : "UNMATCHED";
    }

    private void logRequest(String outcome, long elapsed) {
        // Logstash emits correlation fields from MDC and rejects duplicate fluent keys.
        LOG.atInfo().addKeyValue("timestamp", Instant.now().toString())
                .addKeyValue("service", properties.role()).addKeyValue("serviceVersion", "0.1.0-SNAPSHOT")
                .addKeyValue("environment", properties.environment()).addKeyValue("event", "http_request")
                .addKeyValue("outcome", outcome)
                .addKeyValue("durationMs", elapsed / 1_000_000.0).log("http_request");
    }
}
