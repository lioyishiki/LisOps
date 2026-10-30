package io.lisops.controlplane.hosts.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.hosts.entity.HostGroupEntity;
import java.util.List;
import java.util.Set;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 映射分组元数据，显式保持可见成员统计、分组锁及版本裁决 SQL。 */
@Mapper
public interface HostGroupMapper extends BaseMapper<HostGroupEntity> {
    /**
     * 按名称与 实体 ID 返回分组及当前身份可见成员数。
     *
     * @param visibleHosts 当前身份可见主机
     * @return 包含可见成员数的分组列表
     */
    List<HostGroupEntity> listVisible(@Param("visibleHosts") Set<EntityId> visibleHosts);

    /**
     * 查询指定分组及可见成员数。
     *
     * @param groupId 分组标识
     * @param visibleHosts 当前身份可见主机
     * @return 分组记录，未找到时为 null
     */
    HostGroupEntity findVisible(@Param("groupId") EntityId groupId, @Param("visibleHosts") Set<EntityId> visibleHosts);

    /**
     * 锁定分组行，参与成员调整与删除的串行边界。
     *
     * @param groupId 分组标识
     * @return 锁定的分组，未找到时为 null；成员数固定为零，不承担成员查询职责
     */
    HostGroupEntity lockGroup(@Param("groupId") EntityId groupId);

    /**
     * 按请求版本修改分组名并递增版本。
     *
     * @param group 已规范化名称及预期版本
     * @return 实际变更行数
     */
    int updateVersioned(@Param("group") HostGroupEntity group);

    /**
     * 统计分组全部有效成员，删除检查不受调用方可见范围影响。
     *
     * @param groupId 分组标识
     * @return 全部有效成员数
     */
    long countActiveMembers(@Param("groupId") EntityId groupId);

    /**
     * 按显式版本删除分组。
     *
     * @param groupId 分组标识
     * @param version 调用方预期版本
     * @return 实际删除行数
     */
    int deleteVersioned(@Param("groupId") EntityId groupId, @Param("version") long version);
}
