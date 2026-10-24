package io.lisops.foundation.security;

import io.lisops.foundation.http.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

public final class ApiRequestPath {
    private static final Pattern DOT_SEGMENT = Pattern.compile("(?:^|/)\\.{1,2}(?:/|$)");

    private ApiRequestPath() {}

    public static String canonical(HttpServletRequest request) {
        String path = request.getRequestURI();
        // Servlet routing decodes and removes path syntax before Spring matches it. Reject aliases before either guard can skip them.
        if (!path.startsWith("/") || path.indexOf(';') >= 0 || path.indexOf('%') >= 0
                || path.indexOf('\\') >= 0 || path.contains("//") || DOT_SEGMENT.matcher(path).find()) {
            throw new ApiException("BROWSER_REJECTED", "请求路径不符合安全约束", HttpStatus.FORBIDDEN);
        }
        return path.substring(request.getContextPath().length());
    }

    public static boolean isApi(String path) { return path.equals("/api/v1") || path.startsWith("/api/v1/"); }
}
