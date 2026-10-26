package io.lisops.foundation.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Locale;

/** 隐藏客户端提交的用户、角色、主机及权限身份头，身份只能由服务端重建。 */
final class IdentityHeaderRequest extends HttpServletRequestWrapper {
    /** 包装原请求，只屏蔽身份类头并保持其它 Servlet 行为。 */
    IdentityHeaderRequest(HttpServletRequest request) { super(request); }
    /** 读取单值头时隐藏不可信身份类头。 */
    @Override public String getHeader(String name) { return identityHeader(name) ? null : super.getHeader(name); }
    /** 读取多值头时同样隐藏身份头，避免绕过单值过滤。 */
    @Override public Enumeration<String> getHeaders(String name) {
        return identityHeader(name) ? Collections.emptyEnumeration() : super.getHeaders(name);
    }
    /** 从头名称枚举中排除身份头，保证所有访问方式具有一致边界。 */
    @Override public Enumeration<String> getHeaderNames() {
        return Collections.enumeration(Collections.list(super.getHeaderNames()).stream().filter(name -> !identityHeader(name)).toList());
    }
    /** 按不区分大小写的受控前缀识别外部身份声明。 */
    private static boolean identityHeader(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith("x-user") || lower.startsWith("x-role") || lower.startsWith("x-host")
                || lower.startsWith("x-permission") || lower.startsWith("x-lisops-user") || lower.startsWith("x-lisops-principal");
    }
}
