package io.lisops.foundation.http;

import org.springframework.http.HttpStatus;

/** 可向调用方公开的业务异常，只包含稳定错误码、安全消息和 HTTP 状态。 */
public class ApiException extends RuntimeException {
    private final String code;
    private final HttpStatus status;

    /** 保存已脱敏的公开消息、业务码和状态，底层异常应在边界统一映射。 */
    public ApiException(String code, String publicMessage, HttpStatus status) {
        super(publicMessage);
        this.code = code;
        this.status = status;
    }

    /** 返回供调用方判断错误类别的稳定业务码。 */
    public String code() { return code; }
    /** 返回该业务错误应使用的 HTTP 状态。 */
    public HttpStatus status() { return status; }
}
