package io.lisops.controlplane.identity;

import java.util.Set;

public final class IdentityActions {
    public static final Set<String> ALL = Set.of("host:read", "host:write", "host:grant", "group:read", "group:write",
            "identity:manage", "audit:read", "credential:issue", "credential:read", "credential:revoke");
    private IdentityActions() {}
}
