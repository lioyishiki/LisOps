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

/** 在控制器调用前验证规范路径、当前账户权限和写请求 CSRF。 */
@Component
public class AuthorizationInterceptor implements HandlerInterceptor {
    private final SecurityAccess access;
    private final BrowserSessions sessions;
    /** 注入实时权威访问与浏览器会话校验依赖。 */
    public AuthorizationInterceptor(SecurityAccess access, BrowserSessions sessions) { this.access = access; this.sessions = sessions; }

    /** 按规范路由验证认证、动作权限及写请求 CSRF，只有明确公开入口可以绕过登录。 */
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
    /** 优先读取方法权限，否则查找控制器合并后的类级权限声明。 */
    static RequiresAction permission(HandlerMethod method) {
        RequiresAction annotation = method.getMethodAnnotation(RequiresAction.class);
        return annotation == null ? AnnotatedElementUtils.findMergedAnnotation(method.getBeanType(), RequiresAction.class) : annotation;
    }
    /** 识别 API 请求并拒绝原始路径与已匹配业务路由不一致的别名。 */
    private static boolean apiRequest(HttpServletRequest request, String path) {
        if (ApiRequestPath.isApi(path)) return true;
        Object mapping = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (mapping instanceof String template && ApiRequestPath.isApi(template)) {
            throw new ApiException("BROWSER_REJECTED", "请求路径与路由不一致", HttpStatus.FORBIDDEN);
        }
        return false;
    }
    /** 仅为精确方法与路径的登录挑战、登录入口开放匿名访问。 */
    private static boolean publicLogin(HttpServletRequest request, String path) {
        return request.getMethod().equals("GET") && path.equals("/api/v1/auth/login-nonce")
                || request.getMethod().equals("POST") && path.equals("/api/v1/auth/login");
    }
}
