package io.lisops.controlplane.identity.integration;

import io.lisops.controlplane.identity.service.SecurityAccess;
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
    /**
     * 注入实时权威访问与浏览器会话校验依赖。
     *
     * @param access 逐请求读取权威状态的动作与主机资源授权组件
     * @param sessions 处理 Redis 会话、Cookie 和 CSRF 校验的组件
     */
    public AuthorizationInterceptor(SecurityAccess access, BrowserSessions sessions) { this.access = access; this.sessions = sessions; }

    /**
     * 按规范路由验证认证、动作权限及写请求 CSRF，只有明确公开入口可以绕过登录。
     *
     * @param request 当前 Servlet 请求，用于读取路径、身份和浏览器证明
     * @param response 当前 Servlet 响应，用于写入 Cookie、安全响应头或错误状态
     * @param handler 当前 MVC 路由匹配到的处理器对象
     * @return 请求无需业务授权或已通过当前身份、动作及 CSRF 检查时为 true；拒绝路径抛出异常
     */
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
    /**
     * 优先读取方法权限，否则查找控制器合并后的类级权限声明。
     *
     * @param method 需要查找方法级或类级权限声明的 MVC 处理方法
     * @return 方法优先、其次类级的动作声明；均未声明时为 null
     */
    public static RequiresAction permission(HandlerMethod method) {
        RequiresAction annotation = method.getMethodAnnotation(RequiresAction.class);
        return annotation == null ? AnnotatedElementUtils.findMergedAnnotation(method.getBeanType(), RequiresAction.class) : annotation;
    }
    /**
     * 识别 API 请求并拒绝原始路径与已匹配业务路由不一致的别名。
     *
     * @param request 当前 Servlet 请求，用于读取路径、身份和浏览器证明
     * @param path 当前已规范校验的请求路径
     * @return 规范路径是业务 API 时为 true，普通非 API 路径为 false；映射矛盾时拒绝
     * @throws ApiException 原始规范路径不是 API，但 MVC 已匹配到 API 路由
     */
    private static boolean apiRequest(HttpServletRequest request, String path) {
        if (ApiRequestPath.isApi(path)) return true;
        Object mapping = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (mapping instanceof String template && ApiRequestPath.isApi(template)) {
            throw new ApiException("BROWSER_REJECTED", "请求路径与路由不一致", HttpStatus.FORBIDDEN);
        }
        return false;
    }
    /**
     * 仅为精确方法与路径的登录挑战、登录入口开放匿名访问。
     *
     * @param request 当前 Servlet 请求，用于读取路径、身份和浏览器证明
     * @param path 当前已规范校验的请求路径
     * @return 请求方法与精确登录挑战或登录路由匹配时为 true
     */
    private static boolean publicLogin(HttpServletRequest request, String path) {
        return request.getMethod().equals("GET") && path.equals("/api/v1/auth/login-nonce")
                || request.getMethod().equals("POST") && path.equals("/api/v1/auth/login");
    }
}
