package io.lisops.controlplane.identity.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.identity.dto.IdentityDtos.Principal;
import io.lisops.foundation.http.ApiException;
import java.util.Collection;
import java.util.Set;

/** 定义请求身份、动作与主机范围授权的调用合同，具体执行与事务由实现承担。 */
public interface SecurityAccess {

    /**
     * 核对恢复权威、Redis 会话及数据库账户和会话记录，再实时读取动作权限。
     *
     * @return 经过恢复、Redis 及数据库权威重新核验的当前用户主体
     * @throws ApiException 当前请求缺少可重新核验的有效会话身份
     */
    Principal current();

    /**
     * 取得本请求已认证的用户标识，防止身份变更后丢失审计主体。
     *
     * @return 本请求先前已通过权威认证的用户 实体 ID
     * @throws IllegalStateException 当前请求尚未记录经过认证的审计主体
     */
    EntityId auditActor();

    /**
     * 要求动作同时属于平台白名单与当前用户权限集合。
     *
     * @param action 需要校验或记录的固定动作权限标识
     */
    void requireAction(String action);

    /**
     * 以统一批量资源检查校验单个主机授权。
     *
     * @param hostId 目标主机资产的唯一标识
     */
    void requireHost(EntityId hostId);

    /**
     * 完整检查目标主机集合，任一越权都拒绝整批请求。
     *
     * @param hostIds 本次操作必须完整验证的主机标识集合
     */
    void requireHosts(Collection<EntityId> hostIds);

    /**
     * 返回当前认证主体在当前恢复代际中的显式主机授权集合。
     *
     * @return 当前用户在当前恢复代际被显式授权的有效主机标识集合；没有授权时为空集合
     */
    Set<EntityId> visibleHostIds();
}
