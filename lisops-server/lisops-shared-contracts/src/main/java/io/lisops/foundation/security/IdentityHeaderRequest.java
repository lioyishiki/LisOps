package io.lisops.foundation.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Locale;

final class IdentityHeaderRequest extends HttpServletRequestWrapper {
    IdentityHeaderRequest(HttpServletRequest request) { super(request); }
    @Override public String getHeader(String name) { return identityHeader(name) ? null : super.getHeader(name); }
    @Override public Enumeration<String> getHeaders(String name) {
        return identityHeader(name) ? Collections.emptyEnumeration() : super.getHeaders(name);
    }
    @Override public Enumeration<String> getHeaderNames() {
        return Collections.enumeration(Collections.list(super.getHeaderNames()).stream().filter(name -> !identityHeader(name)).toList());
    }
    private static boolean identityHeader(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith("x-user") || lower.startsWith("x-role") || lower.startsWith("x-host")
                || lower.startsWith("x-permission") || lower.startsWith("x-lisops-user") || lower.startsWith("x-lisops-principal");
    }
}
