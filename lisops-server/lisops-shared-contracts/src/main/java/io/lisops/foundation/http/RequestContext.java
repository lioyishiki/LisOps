package io.lisops.foundation.http;

/** 绑定单次 HTTP 请求的追踪信息，通过线程局部变量供同线程组件读取。 */
public record RequestContext(String requestId, String traceId, String spanId, String traceparent) {
    private static final ThreadLocal<RequestContext> CURRENT = new ThreadLocal<>();

    /** 读取当前线程的请求上下文；请求外调用可能为空。 */
    public static RequestContext current() {
        return CURRENT.get();
    }

    /** 在进入请求链前绑定上下文，调用方须在结束时清理。 */
    static void attach(RequestContext context) {
        CURRENT.set(context);
    }

    /** 移除线程局部上下文，防止线程复用串入其它请求。 */
    static void clear() {
        CURRENT.remove();
    }
}
