package io.lisops.controlplane.identity;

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
    /** 注入登录挑战、认证、会话、权威访问和退出服务，构成 HTTP 认证边界。 */
    public AuthenticationController(AuthenticationService authentication, LoginNonces nonces, BrowserSessions sessions,
                                    SecurityAccess access, SessionRevocationService revocations) {
        this.authentication = authentication; this.nonces = nonces; this.sessions = sessions; this.access = access; this.revocations = revocations;
    }
    /** 承载浏览器登录输入及一次性挑战，文本输出必须脱敏。 */
    public record LoginRequest(@NotBlank @Pattern(regexp = "[a-z0-9][a-z0-9_.-]{2,63}") String username,
                               @NotBlank @Size(max = 256) String password, @NotBlank @Size(max = 128) String nonce) {
        /** 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。 */
        @Override public String toString() { return "LoginRequest[REDACTED]"; }
    }
    /** 向浏览器返回当前主体、动作权限与 CSRF 信息，隐藏文本输出中的令牌。 */
    public record SessionView(UUID userId, String username, Set<String> permissions, String csrfToken, String recoveryGeneration) {
        /** 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。 */
        @Override public String toString() { return "SessionView[REDACTED]"; }
    }

    /** 签发与浏览器 Cookie 绑定的一次性登录挑战。 */
    @GetMapping("/login-nonce") @PublicAuthentication
    public ApiResponse<LoginNonces.Challenge> nonce(HttpServletResponse response) { return ApiResponse.success(nonces.issue(response)); }

    /** 先消费登录挑战再认证账户，成功后只通过 Cookie 写入会话令牌。 */
    @PostMapping("/login") @PublicAuthentication
    public ApiResponse<SessionView> login(@Valid @RequestBody LoginRequest submitted, HttpServletRequest request, HttpServletResponse response) {
        nonces.consume(submitted.nonce(), request, response);
        String source = request.getHeader("X-Lisops-Client-Address");
        if (source == null) source = request.getRemoteAddr();
        var result = authentication.login(new AuthenticationService.LoginIdentity(submitted.username(), submitted.password(), source));
        sessions.writeSessionCookie(response, result.session().token());
        return ApiResponse.success(view(result.principal(), result.session().csrfToken()));
    }
    /** 重新验证当前会话权威并返回用户权限与 CSRF 令牌。 */
    @GetMapping("/session") @Authenticated
    public ApiResponse<SessionView> session(HttpServletRequest request) {
        return ApiResponse.success(view(access.current(), sessions.csrfToken(sessions.token(request))));
    }
    /** 先持久化数据库退出状态，再清理 Redis 会话与浏览器 Cookie。 */
    @PostMapping("/logout") @Authenticated
    public ApiResponse<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        var principal = access.current();
        var session = sessions.subject(sessions.token(request));
        revocations.revoke(UUID.fromString(session.sessionId()), principal.userId());
        sessions.revoke(sessions.token(request));
        sessions.clearSessionCookie(response);
        return ApiResponse.success(null);
    }
    /** 将当前认证主体映射为不包含会话令牌的浏览器响应。 */
    private static SessionView view(SecurityAccess.Principal principal, String csrf) {
        return new SessionView(principal.userId(), principal.username(), principal.permissions(), csrf, principal.recoveryGeneration());
    }
}
