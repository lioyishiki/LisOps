package io.lisops.controlplane.hosts.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.hosts.dto.HostTypes;

/** 定义主机资产查询、维护与批量分组的业务合同，统一动作和资源授权边界。 */
public interface HostService {
    /**
     * 核对主机读取动作，只对当前用户可见的主机分页。
     *
     * @param filter 包含分页、排序与分组、名称、注册状态的组合条件
     * @return 显式主机授权范围内的当前页资产及过滤总数
     */
    HostTypes.Page<HostTypes.Host> page(HostTypes.HostFilter filter);

    /**
     * 读取主机存在性后验证资源授权，避免动作权限代替资源范围。
     *
     * @param hostId 目标主机资产的唯一标识
     * @return 未删除主机的公开资产资料、分组归属及当前版本
     */
    HostTypes.Host find(EntityId hostId);

    /**
     * 校验地址并锁定分组，创建资产、创建者授权与审计原子提交。
     *
     * @param request 需要创建的资产标识、地址、平台和可选分组
     * @return 未删除主机的公开资产资料、分组归属及当前版本
     * @throws io.lisops.foundation.http.ApiException 已有相同资产标识的有效主机
     */
    HostTypes.Host create(HostTypes.HostCreate request);

    /**
     * 核对资源权限、地址与分组后按版本写入，并将重复数据转换为冲突。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param request 需要替换的资产资料及调用方读取到的版本
     * @return 未删除主机的公开资产资料、分组归属及当前版本
     * @throws io.lisops.foundation.http.ApiException 修改后的资产标识与其他有效主机重复
     */
    HostTypes.Host update(EntityId hostId, HostTypes.HostUpdate request);

    /**
     * 验证动作和资源范围后按版本逻辑删除，成功审计与删除共享事务。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param version 调用方读取到的乐观锁版本，更新时必须仍然匹配
     */
    void delete(EntityId hostId, long version);

    /**
     * 先去重并锁定全部主机，完整验证范围后才写入，任一失败回滚整批。
     *
     * @param request 包含全部目标主机版本和目标分组的批量请求
     * @throws io.lisops.foundation.http.ApiException 批量主机标识重复，或请求中的主机不存在、已经删除
     */
    void assignGroup(HostTypes.BatchGroup request);
}
