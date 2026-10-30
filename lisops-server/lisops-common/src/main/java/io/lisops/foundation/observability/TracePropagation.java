package io.lisops.foundation.observability;

import io.lisops.foundation.http.RequestContext;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** 仅适配项目的 HTTP 旧头策略；W3C 编解码和跨度身份全部由同一 SDK 负责。 */
@Component
public final class TracePropagation {
    private static final Pattern TRACEPARENT = Pattern.compile("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}");
    private static final Pattern TRACE_ID = Pattern.compile("[0-9a-f]{32}");
    private static final TextMapGetter<String> HEADER = new TextMapGetter<>() {
        /**
         * @param carrier 单一原始追踪头
         * @return 此受限载体仅提供 traceparent，不传播额外身份或秘密
         */
        @Override public Iterable<String> keys(String carrier) { return List.of("traceparent"); }
        /**
         * @param carrier 单一原始追踪头
         * @param key 标准传播器查询的头名称
         * @return 仅 traceparent 查询返回原始头
         */
        @Override public String get(String carrier, String key) { return key.equals("traceparent") ? carrier : null; }
    };
    private final OpenTelemetry telemetry;
    private final Tracer tracer;

    /**
     * @param telemetry HTTP 和 RPC 共同使用、由 Spring 管理的唯一 SDK
     */
    public TracePropagation(OpenTelemetry telemetry) {
        this.telemetry = telemetry;
        this.tracer = telemetry.getTracer("io.lisops.foundation");
    }

    /** @return 供官方传输 instrumentation 使用的同一 SDK */
    public OpenTelemetry telemetry() { return telemetry; }

    /**
     * 保留合法 W3C 优先、非法或全零头回退旧标识的 HTTP 合同。
     *
     * @param method 已限制为已知方法或 OTHER 的低基数方法
     * @param incoming 可能缺失、非法或全零的外部 W3C 头
     * @param legacy 可能缺失或非法的旧 X-Trace-Id
     * @return SDK 创建的真实服务端跨度，调用方必须结束
     */
    public Span serverSpan(String method, String incoming, String legacy) {
        Context parent = httpParent(incoming, legacy);
        // IdGenerator SPI 只在创建无父根跨度时读取此已验证上下文；不创建虚构父跨度。
        try (Scope ignored = parent.makeCurrent()) {
            return tracer.spanBuilder("HTTP " + method).setSpanKind(SpanKind.SERVER).setParent(parent).startSpan();
        }
    }

    /**
     * @param incoming 外部 W3C 头
     * @param legacy 旧关联标识
     * @return W3C 远端父上下文，或保留合法旧 traceId 的无父根上下文
     */
    private Context httpParent(String incoming, String legacy) {
        if (incoming != null && TRACEPARENT.matcher(incoming).matches()
                && !incoming.substring(3, 35).equals("0".repeat(32))
                && !incoming.substring(36, 52).equals("0".repeat(16))) return parent(incoming);
        String traceId = legacy != null && TRACE_ID.matcher(legacy).matches() && !legacy.equals("0".repeat(32)) ? legacy : null;
        return LegacyTraceIdGenerator.compatibleRoot(traceId);
    }

    /**
     * gRPC 调用显式携带经过业务边界建立的上下文，官方拦截器在此父节点下创建客户端跨度。
     *
     * @param traceparent 已建立请求上下文的 W3C 头
     * @return 由官方 W3C 传播器提取的父上下文
     */
    public Context parent(String traceparent) {
        return telemetry.getPropagators().getTextMapPropagator().extract(Context.root(), traceparent, HEADER);
    }

    /**
     * 同线程真实父跨度优先；跨线程显式传递时由官方传播器恢复已有身份。
     *
     * @param request 业务明确传入的既有请求上下文
     * @return 属于该次请求的 SDK 父上下文，不继承其他请求的当前跨度
     */
    public Context parent(RequestContext request) {
        var active = Span.current().getSpanContext();
        return active.getTraceId().equals(request.traceId()) && active.getSpanId().equals(request.spanId())
                ? Context.current() : parent(request.traceparent());
    }

    /**
     * @param span SDK 创建的当前真实服务端跨度
     * @param requestId 已完成安全格式校验的 HTTP 请求标识
     * @return 与当前真实跨度及标准注入头一致的既有业务上下文
     */
    public RequestContext requestContext(Span span, String requestId) {
        var headers = new HashMap<String, String>();
        telemetry.getPropagators().getTextMapPropagator().inject(Context.root().with(span), headers, HashMap::put);
        var identity = span.getSpanContext();
        return new RequestContext(requestId, identity.getTraceId(), identity.getSpanId(), headers.get("traceparent"));
    }
}
