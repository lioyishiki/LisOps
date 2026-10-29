package io.lisops.controlplane.identity.validation;

import io.lisops.foundation.http.ApiException;
import org.springframework.http.HttpStatus;

/** 统一公开登录失败原因，防止暴露账户存在性和锁定细节。 */
public class LoginRejected extends ApiException {
    /** 创建固定认证失败响应，避免区分未知账户、错密、禁用或锁定。 */
    public LoginRejected() { super("AUTH_FAILED", "账号或密码错误，或当前无法登录", HttpStatus.UNAUTHORIZED); }
}
