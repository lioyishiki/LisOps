package io.lisops.controlplane.identity.service;

import io.lisops.contracts.EntityId;
import java.util.UUID;

/** 定义数据库会话退出与同事务审计的调用合同，执行与事务由实现承担。 */
public interface SessionRevocationService {

    /**
     * 仅撤销属于当前用户的未撤销数据库会话，并在同一事务记录退出审计。
     *
     * @param sessionId 需要撤销且必须属于当前用户的数据库会话标识
     * @param userId 目标用户的唯一标识
     */
    void revoke(UUID sessionId, EntityId userId);
}
