package io.lisops.foundation.security;

import io.lisops.foundation.http.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

/** 在路由和身份边界之前拒绝路径别名，避免不同层解析差异导致绕过。 */
public final class ApiRequestPath {
    private static final Pattern DOT_SEGMENT = Pattern.compile("(?:^|/)\\.{1,2}(?:/|$)");

    /** 禁止实例化纯路径校验工具。 */
    private ApiRequestPath() {}

    /** 拒绝编码、矩阵参数、重复斜杠和点段等别名，再移除已知 Servlet 上下文前缀。 */
    public static String canonical(HttpServletRequest request) {
        String path = request.getRequestURI();
        // Servlet 会先解码并规整路径，必须在安全前缀判断前拒绝别名，避免两层路由解释不同。
        if (!path.startsWith("/") || path.indexOf(';') >= 0 || path.indexOf('%') >= 0
                || path.indexOf('\\') >= 0 || path.contains("//") || DOT_SEGMENT.matcher(path).find()) {
            throw new ApiException("BROWSER_REJECTED", "请求路径不符合安全约束", HttpStatus.FORBIDDEN);
        }
        return path.substring(request.getContextPath().length());
    }

    /** 精确判断业务 API 根路径或其子路径，避免版本前缀相似路径误匹配。 */
    public static boolean isApi(String path) { return path.equals("/api/v1") || path.startsWith("/api/v1/"); }
}
