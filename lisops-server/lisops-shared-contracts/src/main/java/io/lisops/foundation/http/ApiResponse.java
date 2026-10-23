package io.lisops.foundation.http;

// Envelope fields are fixed by the HTTP wire contract.
public record ApiResponse<T>(String code, String message, T data, String requestId, String traceId) {
    public static <T> ApiResponse<T> success(T payload) {
        RequestContext context = RequestContext.current();
        return new ApiResponse<>("OK", "成功", payload, context.requestId(), context.traceId());
    }

    public static ApiResponse<Void> failure(String code, String message) {
        RequestContext context = RequestContext.current();
        return new ApiResponse<>(code, message, null, context.requestId(), context.traceId());
    }
}
