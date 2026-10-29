package io.lisops.controlplane.hosts.repository;

import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.validation.HostValidation;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** 持久化分组元数据，以行锁和版本条件保护分组成员关系。 */
@Repository
public class HostGroupRepository {
    private final NamedParameterJdbcTemplate jdbc;

    /**
     * 创建命名参数 JDBC 入口，保持分组查询与变更参数化。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     */
    HostGroupRepository(JdbcTemplate jdbc) { this.jdbc = new NamedParameterJdbcTemplate(jdbc); }

    /**
     * 按稳定名称顺序返回全部分组，并只统计调用者可见主机。
     *
     * @param visibleHosts 当前用户被显式授权的有效主机标识集合
     * @return 全部分组及调用者可见成员数；没有分组时为空列表
     */
    public List<HostTypes.Group> list(Set<UUID> visibleHosts) {
        return jdbc.query(selectGroups(visibleHosts) + " ORDER BY g.name,g.id",
                new MapSqlParameterSource("visible", visibleHosts), HostGroupRepository::group);
    }

    /**
     * 读取指定分组及按可见范围统计的成员数。
     *
     * @param groupId 必须存在的目标主机分组标识
     * @param visibleHosts 当前用户被显式授权的有效主机标识集合
     * @return 分组公开资料及当前用户可见的有效成员数
     */
    public HostTypes.Group find(UUID groupId, Set<UUID> visibleHosts) {
        return jdbc.query(selectGroups(visibleHosts) + " WHERE g.id=:id", id(groupId).addValue("visible", visibleHosts),
                HostGroupRepository::group).stream()
                .findFirst().orElseThrow(HostValidation::missing);
    }

    /**
     * 锁定分组行，使成员调整、重命名和删除遵循同一串行边界。
     *
     * @param groupId 必须存在的目标主机分组标识
     * @throws io.lisops.foundation.http.ApiException 目标主机分组不存在
     */
    public void lock(UUID groupId) {
        List<UUID> matches = jdbc.query("SELECT id FROM host_groups WHERE id=:id FOR UPDATE", id(groupId),
                (row, rowNumber) -> row.getObject("id", UUID.class));
        if (matches.isEmpty()) throw HostValidation.missing();
    }

    /**
     * 保存去除两端空白的分组名称。
     *
     * @param groupId 可选分组标识；null 表示不属于任何分组
     * @param name 分组显示名称，保存时去除两端空白
     */
    public void insert(UUID groupId, String name) {
        jdbc.update("INSERT INTO host_groups(id,name) VALUES(:id,:name)", id(groupId).addValue("name", name.strip()));
    }

    /**
     * 使用请求版本更新分组并递增版本，未命中时抛出冲突。
     *
     * @param groupId 必须存在的目标主机分组标识
     * @param request 待保存分组名称及调用方读取到的版本
     * @throws io.lisops.foundation.http.ApiException 分组不存在，或版本已被其他请求修改
     */
    public void update(UUID groupId, HostTypes.GroupUpdate request) {
        int changed = jdbc.update("UPDATE host_groups SET name=:name,version=version+1,updated_at=CURRENT_TIMESTAMP"
                + " WHERE id=:id AND version=:version", id(groupId).addValue("name", request.name().strip())
                .addValue("version", request.version()));
        if (changed != 1) throw HostValidation.conflict();
    }

    /**
     * 要求分组没有有效成员，再按版本条件删除。
     *
     * @param groupId 必须存在的目标主机分组标识
     * @param version 调用方读取到的乐观锁版本，更新时必须仍然匹配
     * @throws io.lisops.foundation.http.ApiException 分组不存在、版本已变化，或仍有未删除主机成员
     */
    public void delete(UUID groupId, long version) {
        Long members = jdbc.queryForObject("SELECT COUNT(*) FROM hosts WHERE group_id=:id AND deleted_at IS NULL",
                id(groupId), Long.class);
        if (members != 0) throw HostValidation.conflict();
        if (jdbc.update("DELETE FROM host_groups WHERE id=:id AND version=:version", id(groupId).addValue("version", version)) != 1) {
            throw HostValidation.conflict();
        }
    }

    /**
     * 构造分组标识的命名参数绑定。
     *
     * @param groupId 必须存在的目标主机分组标识
     * @return 绑定目标分组标识的命名参数集合
     */
    private static MapSqlParameterSource id(UUID groupId) { return new MapSqlParameterSource("id", groupId); }

    /**
     * 生成分组与可见成员数量投影，空授权集合显式不计入任何主机。
     *
     * @param visibleHosts 当前用户被显式授权的有效主机标识集合
     * @return 包含全部分组资料和可见有效成员数的固定结构 SELECT 语句
     */
    private static String selectGroups(Set<UUID> visibleHosts) {
        String scope = visibleHosts.isEmpty() ? "FALSE" : "h.id IN (:visible)";
        return "SELECT g.*, (SELECT COUNT(*) FROM hosts h WHERE h.group_id=g.id AND h.deleted_at IS NULL AND "
                + scope + ") AS member_count FROM host_groups g";
    }

    /**
     * 将数据库分组元数据及成员数量映射为公开视图。
     *
     * @param row 当前 JDBC 查询返回的数据库行
     * @param rowNumber JDBC 行映射回调传入的行序号，本映射不依赖该值
     * @return 分组公开资料及当前用户可见的有效成员数
     * @throws SQLException 读取当前数据库行的字段、数组或时间失败
     */
    private static HostTypes.Group group(ResultSet row, int rowNumber) throws SQLException {
        return new HostTypes.Group(row.getObject("id", UUID.class), row.getString("name"), row.getLong("member_count"),
                row.getLong("version"), row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant());
    }
}
