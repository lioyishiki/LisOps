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

    /**
     * 拒绝编码、矩阵参数、重复斜杠和点段等别名，再移除已知 Servlet 上下文前缀。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @return 通过别名拒绝校验且移除 Servlet 上下文前缀的路径
     * @throws ApiException 路径不是规范绝对路径或包含可被不同路由层解释为别名的形式
     */
    public static String canonical(HttpServletRequest request) {
        return canonical(request.getRequestURI(), request.getContextPath());
    }

    /**
     * 在任何框架解码前验证原始路径，使 Servlet 与响应式网关共用相同安全合同。
     *
     * @param path 未解码的绝对请求路径
     * @param contextPath 框架确认的应用上下文前缀
     * @return 移除上下文前缀后的规范路径
     * @throws ApiException 请求路径包含不允许的路由别名
     */
    public static String canonical(String path, String contextPath) {
        // Servlet 会先解码并规整路径，必须在安全前缀判断前拒绝别名，避免两层路由解释不同。
        if (!path.startsWith("/") || path.indexOf(';') >= 0 || path.indexOf('%') >= 0
                || path.indexOf('\\') >= 0 || path.contains("//") || DOT_SEGMENT.matcher(path).find()) {
            throw new ApiException("BROWSER_REJECTED", "请求路径不符合安全约束", HttpStatus.FORBIDDEN);
        }
        return path.substring(contextPath.length());
    }

    /**
     * 精确判断业务 API 根路径或其子路径，避免版本前缀相似路径误匹配。
     *
     * @param path 已经完成规范路径检查并移除上下文的路径
     * @return 路径精确为 /api/v1 或以 /api/v1/ 开头时为 true
     */
    public static boolean isApi(String path) { return path.equals("/api/v1") || path.startsWith("/api/v1/"); }
}
