package io.lisops.controlplane.identity.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.identity.validation.IdentityActions;
import org.springframework.stereotype.Component;

/** 将权限拒绝映射为固定安全动作标识并独立记录审计。 */
@Component
public class AccessAudit {
    private final AuditWriter audit;
    /**
     * 注入独立事务审计服务，确保拒绝记录不随调用方回滚。
     *
     * @param audit 写入固定标识符事件的事务审计服务
     */
    public AccessAudit(AuditWriter audit) { this.audit = audit; }
    /**
     * 仅记录已知动作或固定未声明标识，防止任意权限文本写入审计。
     *
     * @param userId 目标用户的唯一标识
     * @param action 需要校验或记录的固定动作权限标识
     * @param target 审计目标的固定资源标识，不包含任意业务文本
     */
    public void denied(EntityId userId, String action, String target) {
        String safeAction = IdentityActions.ALL.contains(action) || "host:access".equals(action) ? action : "action:undeclared";
        audit.denied(userId.toString(), safeAction, target, "DENIED");
    }
}
