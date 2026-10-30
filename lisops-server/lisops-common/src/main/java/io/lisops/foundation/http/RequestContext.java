package io.lisops.foundation.http;

/**
 * 绑定单次 HTTP 请求的追踪信息，通过线程局部变量供同线程组件读取。
 *
 * @param requestId 单个 HTTP 请求的安全关联标识
 * @param traceId 整条调用链共享的十六进制标识
 * @param spanId 当前服务端跨度的十六进制标识
 * @param traceparent W3C traceparent 头的规范文本
 */
public record RequestContext(String requestId, String traceId, String spanId, String traceparent) {
    private static final ThreadLocal<RequestContext> CURRENT = new ThreadLocal<>();

    /**
     * 读取当前线程的请求上下文；请求外调用可能为空。
     *
     * @return 当前线程已绑定的请求上下文；请求链之外为 null
     */
    public static RequestContext current() {
        return CURRENT.get();
    }

    /**
     * 在进入请求链前绑定上下文，调用方须在结束时清理。
     *
     * @param context 当前调用的请求和 W3C 链路上下文
     */
    static void attach(RequestContext context) {
        CURRENT.set(context);
    }

    /** 移除线程局部上下文，防止线程复用串入其它请求。 */
    static void clear() {
        CURRENT.remove();
    }
}
