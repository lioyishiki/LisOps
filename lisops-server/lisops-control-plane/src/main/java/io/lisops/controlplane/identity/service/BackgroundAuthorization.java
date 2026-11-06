package io.lisops.controlplane.identity.service;

import io.lisops.contracts.EntityId;
import java.util.Set;

/** 后台任务按真实 owner 复验数据库权限，不能继承调度器或 Worker 的服务身份。 */
public interface BackgroundAuthorization {
    /**
     * 核对当前账户和完整资源集合。
     * @param owner 创建人
     * @param hosts 目标主机
     * @param generation 原始可信代际
     */
    void requireTaskOwner(EntityId owner, Set<EntityId> hosts, String generation);
    /**
     * 重验独立审批人的现有动作与主机授权。
     * @param approver 审批人
     * @param hosts 主机
     * @param generation 可信代际
     */
    void requireTaskApprover(EntityId approver, Set<EntityId> hosts, String generation);
}
