package io.lisops.controlplane.hosts.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.hosts.dto.HostTypes;
import java.util.List;

/** 定义主机分组维护与可见成员查询的业务合同。 */
public interface HostGroupService {
    /**
     * 验证分组读取动作后返回按资源授权统计的分组列表。
     *
     * @return 全部分组及调用者可见成员数；没有分组时为空列表
     */
    List<HostTypes.Group> list();

    /**
     * 验证分组读取动作后取得分组详情。
     *
     * @param groupId 必须存在的目标主机分组标识
     * @return 分组公开资料及当前用户可见的有效成员数
     */
    HostTypes.Group find(EntityId groupId);

    /**
     * 同时要求分组与主机读取权限，并将请求固定到指定分组与可见主机集合。
     *
     * @param groupId 必须存在的目标主机分组标识
     * @param filter 包含分页、排序与分组、名称、注册状态的组合条件
     * @return 显式主机授权范围内的当前页资产及过滤总数
     */
    HostTypes.Page<HostTypes.Host> members(EntityId groupId, HostTypes.HostFilter filter);

    /**
     * 在事务中创建分组，名称重复转换为冲突并写入成功审计。
     *
     * @param request 需要创建的分组名称
     * @return 分组公开资料及当前用户可见的有效成员数
     * @throws io.lisops.foundation.http.ApiException 已有同名主机分组
     */
    HostTypes.Group create(HostTypes.GroupCreate request);

    /**
     * 先锁定分组，再按版本更新名称并记录成功审计。
     *
     * @param groupId 必须存在的目标主机分组标识
     * @param request 待保存分组名称及调用方读取到的版本
     * @return 分组公开资料及当前用户可见的有效成员数
     * @throws io.lisops.foundation.http.ApiException 修改后的名称与其他主机分组重复
     */
    HostTypes.Group update(EntityId groupId, HostTypes.GroupUpdate request);

    /**
     * 锁定分组后检查空成员与版本条件，删除及审计一起提交。
     *
     * @param groupId 必须存在的目标主机分组标识
     * @param version 调用方读取到的乐观锁版本，更新时必须仍然匹配
     */
    void delete(EntityId groupId, long version);
}
