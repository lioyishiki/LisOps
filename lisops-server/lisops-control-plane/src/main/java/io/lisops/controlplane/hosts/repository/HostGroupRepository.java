package io.lisops.controlplane.hosts.repository;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.entity.HostGroupEntity;
import io.lisops.controlplane.hosts.mapper.HostGroupMapper;
import io.lisops.controlplane.hosts.validation.HostValidation;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Repository;

/** 持久化分组元数据，以行锁和版本条件保护分组成员关系。 */
@Repository
public class HostGroupRepository {
    private final HostGroupMapper mapper;

    /**
     * 注入参与当前业务事务的分组映射入口。
     *
     * @param mapper 主机分组持久化 Mapper
     */
    HostGroupRepository(HostGroupMapper mapper) { this.mapper = mapper; }

    /**
     * 按稳定名称顺序返回全部分组，并只统计调用者可见主机。
     *
     * @param visibleHosts 当前身份可见主机集合
     * @return 全部分组及可见成员数
     */
    public List<HostTypes.Group> list(Set<EntityId> visibleHosts) {
        return mapper.listVisible(visibleHosts).stream().map(HostGroupRepository::view).toList();
    }

    /**
     * 读取指定分组及按可见范围统计的成员数。
     *
     * @param groupId 分组标识
     * @param visibleHosts 当前身份可见主机集合
     * @return 分组公开资料与可见成员数
     * @throws io.lisops.foundation.http.ApiException 分组不存在
     */
    public HostTypes.Group find(EntityId groupId, Set<EntityId> visibleHosts) {
        HostGroupEntity group = mapper.findVisible(groupId, visibleHosts);
        if (group == null) throw HostValidation.missing();
        return view(group);
    }

    /**
     * 锁定分组行，使成员调整、重命名和删除遵循同一串行边界。
     *
     * @param groupId 必须存在的分组标识
     * @throws io.lisops.foundation.http.ApiException 分组不存在
     */
    public void lock(EntityId groupId) {
        if (mapper.lockGroup(groupId) == null) throw HostValidation.missing();
    }

    /**
     * 保存规范化分组名称，版本与时间使用数据库默认值。
     *
     * @param groupId 新分组标识
     * @param name 保存时去除两端空白的分组名称
     */
    public void insert(EntityId groupId, String name) {
        mapper.insert(new HostGroupEntity(groupId, name.strip(), null, null, null, null));
    }

    /**
     * 使用请求版本更新分组并递增版本，未命中时抛出冲突。
     *
     * @param groupId 分组标识
     * @param request 新名称与调用方预期版本
     * @throws io.lisops.foundation.http.ApiException 分组不存在或版本已经变化
     */
    public void update(EntityId groupId, HostTypes.GroupUpdate request) {
        var group = new HostGroupEntity(groupId, request.name().strip(), null, request.version(), null, null);
        if (mapper.updateVersioned(group) != 1) throw HostValidation.conflict();
    }

    /**
     * 检查全部有效成员后按版本删除，隐藏成员也必须阻止删除。
     *
     * @param groupId 分组标识
     * @param version 调用方预期版本
     * @throws io.lisops.foundation.http.ApiException 分组非空、不存在或版本已经变化
     */
    public void delete(EntityId groupId, long version) {
        if (mapper.countActiveMembers(groupId) != 0) throw HostValidation.conflict();
        if (mapper.deleteVersioned(groupId, version) != 1) throw HostValidation.conflict();
    }

    /**
     * 将表映射与可见成员投影转换为服务公开视图。
     *
     * @param group 数据库返回的分组与成员数
     * @return 具有相同版本与时间的公开分组
     */
    private static HostTypes.Group view(HostGroupEntity group) {
        return new HostTypes.Group(group.id(), group.name(), group.memberCount(), group.version(), group.createdAt(), group.updatedAt());
    }
}
