package io.lisops.controlplane.identity;

import io.lisops.controlplane.audit.AuditWriter;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** 将权限拒绝映射为固定安全动作标识并独立记录审计。 */
@Component
public class AccessAudit {
    private final AuditWriter audit;
    /** 注入独立事务审计服务，确保拒绝记录不随调用方回滚。 */
    public AccessAudit(AuditWriter audit) { this.audit = audit; }
    /** 仅记录已知动作或固定未声明标识，防止任意权限文本写入审计。 */
    public void denied(UUID userId, String action, String target) {
        String safeAction = IdentityActions.ALL.contains(action) || "host:access".equals(action) ? action : "action:undeclared";
        audit.denied(userId.toString(), safeAction, target, "DENIED");
    }
}
