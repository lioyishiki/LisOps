package io.lisops.controlplane.hosts.repository;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.entity.HostEntity;
import io.lisops.controlplane.hosts.mapper.HostMapper;
import io.lisops.controlplane.hosts.validation.HostValidation;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Repository;

/** 在显式可见主机范围内查询资产，将 Mapper 行数裁决转换为业务错误。 */
@Repository
public class HostRepository {
    private final HostMapper mapper;

    /**
     * 使用与当前业务事务共享数据源的主机 Mapper。
     *
     * @param mapper 主机持久化映射入口
     */
    HostRepository(HostMapper mapper) { this.mapper = mapper; }

    /**
     * 只读取尚未逻辑删除的主机资产。
     *
     * @param hostId 目标主机标识
     * @return 未删除主机的公开资料及当前版本
     * @throws io.lisops.foundation.http.ApiException 主机不存在或已经删除
     */
    public HostTypes.Host find(EntityId hostId) {
        HostEntity host = mapper.findActive(hostId);
        if (host == null) throw HostValidation.missing();
        return view(host);
    }

    /**
     * 按 实体 ID 稳定顺序锁行，减少批量请求交错时的死锁风险。
     *
     * @param hostIds 本次操作必须验证的主机标识集合
     * @return 按 实体 ID 顺序锁定的有效主机，不包含已删除或不存在的主机
     */
    public List<HostTypes.Host> lock(Collection<EntityId> hostIds) {
        return mapper.lockActive(hostIds).stream().map(HostRepository::view).toList();
    }

    /**
     * 使用白名单排序、授权范围及组合条件查询主机分页。
     *
     * @param filter 分页、排序与可选筛选条件
     * @param visibleHosts 当前用户被显式授权的主机集合
     * @return 授权范围内的当前页资产及过滤总数
     */
    public HostTypes.Page<HostTypes.Host> page(HostTypes.HostFilter filter, Set<EntityId> visibleHosts) {
        String sorting = HostValidation.sort(filter);
        long total = mapper.countVisible(filter, visibleHosts);
        List<HostTypes.Host> hosts = mapper.pageVisible(filter, visibleHosts, sorting, (filter.page() - 1) * filter.size())
                .stream().map(HostRepository::view).toList();
        return new HostTypes.Page<>(hosts, total, filter.page(), filter.size());
    }

    /**
     * 复用 MyBatis-Plus 保存主机，注册状态、版本和时间仍由数据库生成。
     *
     * @param hostId 新主机标识
     * @param request 待创建的资产资料
     */
    public void insert(EntityId hostId, HostTypes.HostCreate request) {
        mapper.insert(fields(hostId, request, null));
    }

    /**
     * 按版本更新未删除主机并递增版本，拒绝覆盖并发修改。
     *
     * @param hostId 主机标识
     * @param request 完整资产资料及调用方预期版本
     * @throws io.lisops.foundation.http.ApiException 主机不存在、已删除或版本已经变化
     */
    public void update(EntityId hostId, HostTypes.HostUpdate request) {
        if (mapper.updateVersioned(fields(hostId, request.fields(), request.version())) != 1) throw HostValidation.conflict();
    }

    /**
     * 按版本逻辑删除主机，同时清空分组以释放成员关系。
     *
     * @param hostId 主机标识
     * @param version 调用方读取到的预期版本
     * @throws io.lisops.foundation.http.ApiException 主机不存在、已删除或版本已经变化
     */
    public void delete(EntityId hostId, long version) {
        if (mapper.deleteVersioned(hostId, version) != 1) throw HostValidation.conflict();
    }

    /**
     * 按单个主机版本更新分组，任一冲突由上层事务回滚整批操作。
     *
     * @param host 单台主机标识及预期版本
     * @param groupId 新分组，null 表示解除分组
     * @throws io.lisops.foundation.http.ApiException 主机不存在、已删除或版本已经变化
     */
    public void assignGroup(HostTypes.HostVersion host, EntityId groupId) {
        if (mapper.assignGroupVersioned(host, groupId) != 1) throw HostValidation.conflict();
    }

    /**
     * 归一化名称和说明，未提供的数据库默认字段保持为空。
     *
     * @param hostId 主机标识
     * @param request 待持久化资产资料
     * @param version 更新时的预期版本；插入时为 null
     * @return 仅包含本次操作所需字段的持久化实体
     */
    private static HostEntity fields(EntityId hostId, HostTypes.HostCreate request, Long version) {
        return new HostEntity(hostId, request.identifier(), request.name().strip(), request.address(),
                request.description() == null ? "" : request.description(), request.platform(), null,
                request.groupId(), version, null, null);
    }

    /**
     * 将持久化实体转为公开视图，不把表映射细节暴露给服务调用方。
     *
     * @param host 数据库返回的有效主机
     * @return 具有相同资料、版本及时间的公开资产
     */
    private static HostTypes.Host view(HostEntity host) {
        return new HostTypes.Host(host.id(), host.identifier(), host.name(), host.address(), host.description(),
                host.platform(), host.registrationStatus(), host.groupId(), host.version(), host.createdAt(), host.updatedAt());
    }
}
