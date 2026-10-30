package io.lisops.controlplane.identity.controller;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.identity.dto.AuthenticationTypes;
import io.lisops.controlplane.identity.dto.IdentityDtos;
import io.lisops.controlplane.identity.integration.LoginNonces;
import io.lisops.controlplane.identity.service.AuthenticationService;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.identity.service.SessionRevocationService;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.Authenticated;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.PublicAuthentication;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 接收浏览器登录与退出请求，衔接一次性挑战、会话 Cookie 和 CSRF。 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthenticationController {
    private final AuthenticationService authentication;
    private final LoginNonces nonces;
    private final BrowserSessions sessions;
    private final SecurityAccess access;
    private final SessionRevocationService revocations;

    // 这些依赖共同组成 HTTP 认证边界；接口出现独立职责归属时再拆分。
    /**
     * 注入登录挑战、认证、会话、权威访问和退出服务，构成 HTTP 认证边界。
     *
     * @param authentication 协调密码、限流和会话权威的登录服务
     * @param nonces 签发并原子消费浏览器登录挑战的组件
     * @param sessions 处理 Redis 会话、Cookie 和 CSRF 校验的组件
     * @param access 逐请求读取权威状态的动作与主机资源授权组件
     * @param revocations 原子持久化退出状态并写入审计的服务
     */
    public AuthenticationController(AuthenticationService authentication, LoginNonces nonces, BrowserSessions sessions,
                                    SecurityAccess access, SessionRevocationService revocations) {
        this.authentication = authentication; this.nonces = nonces; this.sessions = sessions; this.access = access; this.revocations = revocations;
    }
    /**
     * 承载浏览器登录输入及一次性挑战，文本输出必须脱敏。
     *
     * @param username 符合平台账户编码约束的用户名
     */
    public record LoginRequest(@NotBlank @Pattern(regexp = "[a-z0-9][a-z0-9_.-]{2,63}") String username,
                               @NotBlank @Size(max = 256) String password, @NotBlank @Size(max = 128) String nonce) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "LoginRequest[REDACTED]"; }
    }
    /**
     * 向浏览器返回当前主体、动作权限与 CSRF 信息，隐藏文本输出中的令牌。
     *
     * @param userId 目标用户的唯一标识
     * @param username 符合平台账户编码约束的用户名
     * @param permissions 当前认证主体持有的动作权限集合
     * @param csrfToken 供浏览器写请求使用的当前会话 CSRF 令牌
     * @param recoveryGeneration 该身份或连接绑定的恢复代际
     */
    public record SessionView(EntityId userId, String username, Set<String> permissions, String csrfToken, String recoveryGeneration) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "SessionView[REDACTED]"; }
    }

    /**
     * 签发与浏览器 Cookie 绑定的一次性登录挑战。
     *
     * @param response 当前 Servlet 响应，用于写入 Cookie、安全响应头或错误状态
     * @return 成功响应，其中 data 为与浏览器挑战 Cookie 绑定的五分钟一次性登录挑战
     */
    @GetMapping("/login-nonce") @PublicAuthentication
    public ApiResponse<LoginNonces.Challenge> nonce(HttpServletResponse response) { return ApiResponse.success(nonces.issue(response)); }

    /**
     * 先消费登录挑战再认证账户，成功后只通过 Cookie 写入会话令牌。
     *
     * @param submitted 浏览器提交的用户名、密码及一次性登录挑战
     * @param request 当前 Servlet 请求，用于读取路径、身份和浏览器证明
     * @param response 当前 Servlet 响应，用于写入 Cookie、安全响应头或错误状态
     * @return 成功响应，其中 data 为包含当前主体、动作权限与 CSRF 令牌且不含会话令牌的浏览器视图
     */
    @PostMapping("/login") @PublicAuthentication
    public ApiResponse<SessionView> login(@Valid @RequestBody LoginRequest submitted, HttpServletRequest request, HttpServletResponse response) {
        nonces.consume(submitted.nonce(), request, response);
        String source = request.getHeader("X-Lisops-Client-Address");
        if (source == null) source = request.getRemoteAddr();
        var result = authentication.login(new AuthenticationTypes.LoginIdentity(submitted.username(), submitted.password(), source));
        sessions.writeSessionCookie(response, result.session().token());
        return ApiResponse.success(view(result.principal(), result.session().csrfToken()));
    }
    /**
     * 重新验证当前会话权威并返回用户权限与 CSRF 令牌。
     *
     * @param request 当前 Servlet 请求，用于读取路径、身份和浏览器证明
     * @return 成功响应，其中 data 为包含当前主体、动作权限与 CSRF 令牌且不含会话令牌的浏览器视图
     */
    @GetMapping("/session") @Authenticated
    public ApiResponse<SessionView> session(HttpServletRequest request) {
        return ApiResponse.success(view(access.current(), sessions.csrfToken(sessions.token(request))));
    }
    /**
     * 先持久化数据库退出状态，再清理 Redis 会话与浏览器 Cookie。
     *
     * @param request 当前 Servlet 请求，用于读取路径、身份和浏览器证明
     * @param response 当前 Servlet 响应，用于写入 Cookie、安全响应头或错误状态
     * @return 操作成功响应，其中 data 为 null
     */
    @PostMapping("/logout") @Authenticated
    public ApiResponse<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        var principal = access.current();
        var session = sessions.subject(sessions.token(request));
        revocations.revoke(UUID.fromString(session.sessionId()), principal.userId());
        sessions.revoke(sessions.token(request));
        sessions.clearSessionCookie(response);
        return ApiResponse.success(null);
    }
    /**
     * 将当前认证主体映射为不包含会话令牌的浏览器响应。
     *
     * @param principal 当前请求已通过权威认证的用户、动作和恢复代际
     * @param csrf 当前会话对应的 CSRF 令牌
     * @return 包含当前主体、动作权限与 CSRF 令牌且不含会话令牌的浏览器视图
     */
    private static SessionView view(IdentityDtos.Principal principal, String csrf) {
        return new SessionView(principal.userId(), principal.username(), principal.permissions(), csrf, principal.recoveryGeneration());
    }
}
