package io.lisops.foundation.http;

public record RequestContext(String requestId, String traceId, String spanId, String traceparent) {
    private static final ThreadLocal<RequestContext> CURRENT = new ThreadLocal<>();

    public static RequestContext current() {
        return CURRENT.get();
    }

    static void attach(RequestContext context) {
        CURRENT.set(context);
    }

    static void clear() {
        CURRENT.remove();
    }
}
