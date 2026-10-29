package io.lisops.controlplane.hosts.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.entity.HostEntity;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 复用 MyBatis-Plus 插入资产，显式 SQL 保留可见范围、行锁和版本条件。 */
@Mapper
public interface HostMapper extends BaseMapper<HostEntity> {
    /**
     * 查询未逻辑删除的资产。
     *
     * @param hostId 主机标识
     * @return 存在的资产；未找到时为 null
     */
    HostEntity findActive(@Param("hostId") EntityId hostId);

    /**
     * 按 实体 ID 稳定顺序锁定未删除资产，锁持有至外层事务结束。
     *
     * @param hostIds 待锁定的主机集合
     * @return 实际存在且有效的资产列表
     */
    List<HostEntity> lockActive(@Param("hostIds") Collection<EntityId> hostIds);

    /**
     * 统计授权范围与组合过滤同时命中的资产。
     *
     * @param filter 分页及组合过滤条件
     * @param visibleHosts 当前身份可见主机
     * @return 符合过滤条件的总数
     */
    long countVisible(@Param("filter") HostTypes.HostFilter filter, @Param("visibleHosts") Set<EntityId> visibleHosts);

    /**
     * 查询授权范围内的一页资产，排序片段仅接受仓储验证的白名单结果。
     *
     * @param filter 已验证分页及过滤条件
     * @param visibleHosts 当前身份可见主机
     * @param sorting 已通过 HostValidation.sort 的固定 SQL 片段
     * @param offset 由有效页码与页大小计算的偏移
     * @return 当前页资产，保留同值 实体 ID 次排序
     */
    List<HostEntity> pageVisible(@Param("filter") HostTypes.HostFilter filter,
            @Param("visibleHosts") Set<EntityId> visibleHosts, @Param("sorting") String sorting, @Param("offset") long offset);

    /**
     * 在显式版本与未删除条件下更新资产。
     *
     * @param host 已规范化的资产字段和预期版本
     * @return 实际变更行数
     */
    int updateVersioned(@Param("host") HostEntity host);

    /**
     * 在版本仍匹配时逻辑删除资产并解除分组。
     *
     * @param hostId 主机标识
     * @param version 调用方预期版本
     * @return 实际变更行数
     */
    int deleteVersioned(@Param("hostId") EntityId hostId, @Param("version") long version);

    /**
     * 在版本仍匹配时调整单台主机分组。
     *
     * @param host 主机标识及预期版本
     * @param groupId 新分组，null 表示解除分组
     * @return 实际变更行数
     */
    int assignGroupVersioned(@Param("host") HostTypes.HostVersion host, @Param("groupId") EntityId groupId);
}
