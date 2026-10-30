package io.lisops.foundation.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Locale;

/** 隐藏客户端提交的用户、角色、主机及权限身份头，身份只能由服务端重建。 */
final class IdentityHeaderRequest extends HttpServletRequestWrapper {
    /**
     * 包装原请求，只屏蔽身份类头并保持其它 Servlet 行为。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     */
    IdentityHeaderRequest(HttpServletRequest request) { super(request); }
    /**
     * 读取单值头时隐藏不可信身份类头。
     *
     * @param name 调用方查询的 HTTP 头名；身份类头会被隐藏
     * @return 非身份头的原始值；身份类头或底层不存在的头返回 null
     */
    @Override public String getHeader(String name) { return identityHeader(name) ? null : super.getHeader(name); }
    /**
     * 读取多值头时同样隐藏身份头，避免绕过单值过滤。
     *
     * @param name 调用方查询的 HTTP 头名；身份类头会被隐藏
     * @return 非身份头的原始多值枚举；身份类头返回空枚举
     */
    @Override public Enumeration<String> getHeaders(String name) {
        return identityHeader(name) ? Collections.emptyEnumeration() : super.getHeaders(name);
    }
    /**
     * 从头名称枚举中排除身份头，保证所有访问方式具有一致边界。
     *
     * @return 移除所有身份类头名称后的枚举，可为空
     */
    @Override public Enumeration<String> getHeaderNames() {
        return Collections.enumeration(Collections.list(super.getHeaderNames()).stream().filter(name -> !identityHeader(name)).toList());
    }
    /**
     * 按不区分大小写的受控前缀识别外部身份声明。
     *
     * @param name 需要按不区分大小写规则判定的 HTTP 头名
     * @return 头名按忽略大小写规则属于外部身份声明前缀时为 true
     */
    private static boolean identityHeader(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith("x-user") || lower.startsWith("x-role") || lower.startsWith("x-host")
                || lower.startsWith("x-permission") || lower.startsWith("x-lisops-user") || lower.startsWith("x-lisops-principal");
    }
}
