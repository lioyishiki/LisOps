package io.lisops.controlplane.identity.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.identity.repository.IdentityRepository;
import io.lisops.controlplane.identity.service.SessionRevocationService;
import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 在数据库会话权威中持久化退出状态并同步写入业务审计。 */
@Service("sessionRevocationService")
public class SessionRevocationServiceImpl implements SessionRevocationService {
    private final IdentityRepository identities;
    private final AuditWriter audit;
    private final Clock clock;
    /**
     * 注入数据库、审计与时钟，保证退出状态和审计原子提交。
     *
     * @param identities 数据库会话权威仓储
     * @param audit 写入固定标识符事件的事务审计服务
     * @param clock 统一提供当前时刻的可替换时钟
     */
    public SessionRevocationServiceImpl(IdentityRepository identities, AuditWriter audit, Clock clock) { this.identities = identities; this.audit = audit; this.clock = clock; }
    /**
     * 仅撤销属于当前用户的未撤销数据库会话，并在同一事务记录退出审计。
     *
     * @param sessionId 需要撤销且必须属于当前用户的数据库会话标识
     * @param userId 目标用户的唯一标识
     */
    @Transactional public void revoke(UUID sessionId, EntityId userId) {
        identities.revokeSession(sessionId, userId, clock.instant());
        audit.event(userId.toString(), "auth:logout", "session", "SUCCESS");
    }
}
