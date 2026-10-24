package io.lisops.controlplane.identity;

import io.lisops.foundation.security.Authenticated;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.PublicAuthentication;
import io.lisops.foundation.security.RequiresAction;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Set;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
public class AuthorizationInterceptor implements HandlerInterceptor {
    private final SecurityAccess access;
    private final BrowserSessions sessions;
    public AuthorizationInterceptor(SecurityAccess access, BrowserSessions sessions) { this.access = access; this.sessions = sessions; }

    @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method) || !request.getRequestURI().startsWith("/api/v1/")) return true;
        if (request.getRequestURI().equals("/api/v1/identity") && request.getMethod().equals("GET")) return true;
        if (method.hasMethodAnnotation(PublicAuthentication.class) && publicLogin(request)) return true;
        access.current();
        RequiresAction permission = permission(method);
        if (permission != null) access.requireAction(permission.value());
        else if (!method.hasMethodAnnotation(Authenticated.class)) access.requireAction("undeclared");
        if (Set.of("POST", "PUT", "PATCH", "DELETE").contains(request.getMethod())) sessions.requireCsrf(request);
        return true;
    }
    static RequiresAction permission(HandlerMethod method) {
        RequiresAction annotation = method.getMethodAnnotation(RequiresAction.class);
        return annotation == null ? AnnotatedElementUtils.findMergedAnnotation(method.getBeanType(), RequiresAction.class) : annotation;
    }
    private static boolean publicLogin(HttpServletRequest request) {
        return request.getMethod().equals("GET") && request.getRequestURI().equals("/api/v1/auth/login-nonce")
                || request.getMethod().equals("POST") && request.getRequestURI().equals("/api/v1/auth/login");
    }
}
