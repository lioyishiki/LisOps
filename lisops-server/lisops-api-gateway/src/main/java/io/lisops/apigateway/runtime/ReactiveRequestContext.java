package io.lisops.apigateway.runtime;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.http.RequestContext;
import org.springframework.web.server.ServerWebExchange;

/** 通过请求属性显式共享追踪信息，禁止响应式链路依赖可被线程复用污染的 ThreadLocal。 */
public final class ReactiveRequestContext {
    private static final String ATTRIBUTE = ReactiveRequestContext.class.getName();

    /** 请求上下文仅提供静态访问，不创建独立实例。 */
    private ReactiveRequestContext() {}

    /**
     * 绑定观测过滤器创建的上下文，后续 Reactor 线程切换仍读取同一次请求的身份。
     *
     * @param exchange 当前响应式请求与响应
     * @param context 已由 OpenTelemetry 创建的请求追踪信息
     */
    static void attach(ServerWebExchange exchange, RequestContext context) {
        exchange.getAttributes().put(ATTRIBUTE, context);
        var headers = exchange.getResponse().getHeaders();
        headers.set("X-Request-Id", context.requestId());
        headers.set("X-Trace-Id", context.traceId());
        headers.set("traceparent", context.traceparent());
    }

    /**
     * 判断框架早期失败是否已经经过追踪过滤器，避免重复创建请求跨度。
     *
     * @param exchange 可能在过滤链建立前即失败的请求
     * @return 是否已经拥有真实 SDK 请求上下文
     */
    static boolean isBound(ServerWebExchange exchange) { return exchange.getAttribute(ATTRIBUTE) != null; }

    /**
     * 读取必须由最早观测边界建立的上下文，不回退到线程局部变量。
     *
     * @param exchange 当前响应式请求与响应
     * @return 同一请求的追踪信息
     */
    public static RequestContext current(ServerWebExchange exchange) {
        return exchange.getRequiredAttribute(ATTRIBUTE);
    }

    /**
     * 创建携带当前异步请求身份的统一成功信封。
     *
     * @param <T> 业务载荷类型
     * @param exchange 当前响应式请求与响应
     * @param payload 通过当前接口合同的业务载荷
     * @return 带真实请求和链路身份的成功信封
     */
    public static <T> ApiResponse<T> success(ServerWebExchange exchange, T payload) {
        RequestContext context = current(exchange);
        return new ApiResponse<>("OK", "成功", payload, context.requestId(), context.traceId());
    }

    /**
     * 创建携带当前异步请求身份的统一错误信封。
     *
     * @param exchange 当前响应式请求与响应
     * @param code 允许公开的固定错误码
     * @param message 已脱敏的公开错误消息
     * @return 不含业务载荷的失败信封
     */
    public static ApiResponse<Void> failure(ServerWebExchange exchange, String code, String message) {
        RequestContext context = current(exchange);
        return new ApiResponse<>(code, message, null, context.requestId(), context.traceId());
    }
}
