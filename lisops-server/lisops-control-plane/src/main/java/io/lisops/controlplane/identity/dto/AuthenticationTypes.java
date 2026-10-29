package io.lisops.controlplane.identity.dto;

import io.lisops.foundation.security.BrowserSessions;

/** 保存认证请求和会话结果的数据合同。 */
public final class AuthenticationTypes {
    /** 工具式数据合同不能实例化。 */
    private AuthenticationTypes() {}

    /**
     * 承载服务端登录校验所需的账户、密码与来源，避免凭据进入日志。
     *
     * @param username 符合平台账户编码约束的用户名
     * @param password 待按密码策略校验或验证的密码明文，禁止记录日志
     * @param source 登录请求来源，用于独立的来源维度限流
     */
    public record LoginIdentity(String username, String password, String source) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "LoginIdentity[REDACTED]"; }
    }

    /**
     * 携带新会话与认证主体供 HTTP 边界设置 Cookie，禁止直接输出敏感文本。
     *
     * @param session 新签发会话的令牌、CSRF 信息和数据库会话标识
     * @param principal 当前请求已通过权威认证的用户、动作和恢复代际
     */
    public record LoginResult(BrowserSessions.Issued session, IdentityDtos.Principal principal) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "LoginResult[REDACTED]"; }
    }
}
