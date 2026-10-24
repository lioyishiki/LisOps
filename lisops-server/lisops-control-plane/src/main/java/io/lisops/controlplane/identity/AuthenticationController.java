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

@RestController
@RequestMapping("/api/v1/auth")
public class AuthenticationController {
    private final AuthenticationService authentication;
    private final LoginNonces nonces;
    private final BrowserSessions sessions;
    private final SecurityAccess access;
    private final SessionRevocationService revocations;

    // These collaborators form the HTTP authentication boundary; split when the endpoints gain independent owners.
    public AuthenticationController(AuthenticationService authentication, LoginNonces nonces, BrowserSessions sessions,
                                    SecurityAccess access, SessionRevocationService revocations) {
        this.authentication = authentication; this.nonces = nonces; this.sessions = sessions; this.access = access; this.revocations = revocations;
    }
    public record LoginRequest(@NotBlank @Pattern(regexp = "[a-z0-9][a-z0-9_.-]{2,63}") String username,
                               @NotBlank @Size(max = 256) String password, @NotBlank @Size(max = 128) String nonce) {
        @Override public String toString() { return "LoginRequest[REDACTED]"; }
    }
    public record SessionView(UUID userId, String username, Set<String> permissions, String csrfToken, String recoveryGeneration) {
        @Override public String toString() { return "SessionView[REDACTED]"; }
    }

    @GetMapping("/login-nonce") @PublicAuthentication
    public ApiResponse<LoginNonces.Challenge> nonce(HttpServletResponse response) { return ApiResponse.success(nonces.issue(response)); }

    @PostMapping("/login") @PublicAuthentication
    public ApiResponse<SessionView> login(@Valid @RequestBody LoginRequest submitted, HttpServletRequest request, HttpServletResponse response) {
        nonces.consume(submitted.nonce(), request, response);
        String source = request.getHeader("X-Lisops-Client-Address");
        if (source == null) source = request.getRemoteAddr();
        var result = authentication.login(new AuthenticationService.LoginIdentity(submitted.username(), submitted.password(), source));
        sessions.writeSessionCookie(response, result.session().token());
        return ApiResponse.success(view(result.principal(), result.session().csrfToken()));
    }
    @GetMapping("/session") @Authenticated
    public ApiResponse<SessionView> session(HttpServletRequest request) {
        return ApiResponse.success(view(access.current(), sessions.csrfToken(sessions.token(request))));
    }
    @PostMapping("/logout") @Authenticated
    public ApiResponse<Void> logout(HttpServletRequest request, HttpServletResponse response) {
        var principal = access.current();
        var session = sessions.subject(sessions.token(request));
        revocations.revoke(UUID.fromString(session.sessionId()), principal.userId());
        sessions.revoke(sessions.token(request));
        sessions.clearSessionCookie(response);
        return ApiResponse.success(null);
    }
    private static SessionView view(SecurityAccess.Principal principal, String csrf) {
        return new SessionView(principal.userId(), principal.username(), principal.permissions(), csrf, principal.recoveryGeneration());
    }
}
