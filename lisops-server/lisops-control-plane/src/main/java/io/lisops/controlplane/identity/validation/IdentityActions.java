package io.lisops.controlplane.identity.validation;

import java.util.Set;

/** 维护平台当前支持的动作权限白名单。 */
public final class IdentityActions {
    public static final Set<String> ALL = Set.of("host:read", "host:write", "host:grant", "group:read", "group:write",
            "identity:manage", "audit:read", "credential:issue", "credential:read", "credential:revoke",
            "metric:read", "metric:write", "alert:read", "alert:write", "alert:acknowledge", "evidence:read",
            "task:read", "task:create", "task:approve", "task:cancel", "task:review",
            "schedule:read", "schedule:write", "schedule:approve");
    /** 禁止实例化只提供静态规则与类型定义的工具容器。 */
    private IdentityActions() {}
}
