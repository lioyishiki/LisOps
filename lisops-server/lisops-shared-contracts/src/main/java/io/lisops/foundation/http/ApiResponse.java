package io.lisops.foundation.http;

// 信封字段由 HTTP 线协议固定，修改时必须同步契约与客户端。
/**
 * 字段由 HTTP 线协议固定的响应信封，携带业务结果与请求追踪标识。
 *
 * @param <T> 接口业务载荷类型，错误响应不携带该类型的数据
 * @param code 稳定业务结果码，成功为 OK，其余表示公开错误类别
 * @param message 可向客户端公开的响应消息
 * @param data 响应业务载荷，错误响应使用 null
 * @param requestId 跨服务传播的请求标识；非法追踪字符会映射为摘要
 * @param traceId 诊断及链路传播共享的十六进制链路标识
 */
public record ApiResponse<T>(String code, String message, T data, String requestId, String traceId) {
    /**
     * 基于当前请求上下文创建成功响应，保持请求和链路标识一致。
     *
     * @param <T> 当前成功响应业务载荷的声明类型
     * @param payload 待返回的业务载荷，允许按接口契约为空
     * @return 业务码为 OK 且带当前请求及链路标识的响应，data 等于传入载荷
     */
    public static <T> ApiResponse<T> success(T payload) {
        RequestContext context = RequestContext.current();
        return new ApiResponse<>("OK", "成功", payload, context.requestId(), context.traceId());
    }

    /**
     * 创建无数据体的错误响应，仅接收可公开错误码和消息。
     *
     * @param code 允许向调用方公开的稳定业务或协议错误码
     * @param message 已经脱敏、可放入公开错误响应的消息
     * @return data 为 null 且带当前请求及链路标识的错误响应
     */
    public static ApiResponse<Void> failure(String code, String message) {
        RequestContext context = RequestContext.current();
        return new ApiResponse<>(code, message, null, context.requestId(), context.traceId());
    }
}
