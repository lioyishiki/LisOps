package io.lisops.foundation.http;

// 信封字段由 HTTP 线协议固定，修改时必须同步契约与客户端。
/** 字段由 HTTP 线协议固定的响应信封，携带业务结果与请求追踪标识。 */
public record ApiResponse<T>(String code, String message, T data, String requestId, String traceId) {
    /** 基于当前请求上下文创建成功响应，保持请求和链路标识一致。 */
    public static <T> ApiResponse<T> success(T payload) {
        RequestContext context = RequestContext.current();
        return new ApiResponse<>("OK", "成功", payload, context.requestId(), context.traceId());
    }

    /** 创建无数据体的错误响应，仅接收可公开错误码和消息。 */
    public static ApiResponse<Void> failure(String code, String message) {
        RequestContext context = RequestContext.current();
        return new ApiResponse<>(code, message, null, context.requestId(), context.traceId());
    }
}
