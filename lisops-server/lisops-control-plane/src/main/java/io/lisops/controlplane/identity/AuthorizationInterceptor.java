package io.lisops.controlplane.identity;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.ApiRequestPath;
import io.lisops.foundation.security.Authenticated;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.PublicAuthentication;
import io.lisops.foundation.security.RequiresAction;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Set;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

@Component
public class AuthorizationInterceptor implements HandlerInterceptor {
    private final SecurityAccess access;
    private final BrowserSessions sessions;
    public AuthorizationInterceptor(SecurityAccess access, BrowserSessions sessions) { this.access = access; this.sessions = sessions; }

    @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method)) return true;
        String path = ApiRequestPath.canonical(request);
        if (!apiRequest(request, path)) return true;
        if (path.equals("/api/v1/identity") && request.getMethod().equals("GET")) return true;
        if (method.hasMethodAnnotation(PublicAuthentication.class) && publicLogin(request, path)) return true;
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
    private static boolean apiRequest(HttpServletRequest request, String path) {
        if (ApiRequestPath.isApi(path)) return true;
        Object mapping = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (mapping instanceof String template && ApiRequestPath.isApi(template)) {
            throw new ApiException("BROWSER_REJECTED", "请求路径与路由不一致", HttpStatus.FORBIDDEN);
        }
        return false;
    }
    private static boolean publicLogin(HttpServletRequest request, String path) {
        return request.getMethod().equals("GET") && path.equals("/api/v1/auth/login-nonce")
                || request.getMethod().equals("POST") && path.equals("/api/v1/auth/login");
    }
}
