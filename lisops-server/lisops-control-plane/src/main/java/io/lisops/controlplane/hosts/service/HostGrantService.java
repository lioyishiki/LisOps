package io.lisops.controlplane.hosts.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.hosts.dto.HostTypes;
import java.util.List;

/** 定义当前恢复代际的主机显式授权查询、创建和撤销合同。 */
public interface HostGrantService {
    /**
     * 验证主机授权管理动作及资源范围后读取当前代际授权。
     *
     * @param hostId 目标主机资产的唯一标识
     * @return 当前代际主机授权列表；未授予任何目标时为空列表
     */
    List<HostTypes.Grant> list(EntityId hostId);

    /**
     * 锁定主机后创建授权，推进权限版本并在同一事务写入审计。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param request 用户和角色二选一的主机授权目标
     * @return 属于当前恢复代际的显式主机授权记录
     * @throws io.lisops.foundation.http.ApiException 当前代际已经存在相同的主机授权目标
     */
    HostTypes.Grant create(EntityId hostId, HostTypes.GrantCreate request);

    /**
     * 锁定主机并核对授权归属，撤销授权和权限版本变更原子提交。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param grantId 目标主机授权记录的唯一标识
     */
    void delete(EntityId hostId, EntityId grantId);
}
