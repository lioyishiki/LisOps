package io.lisops.controlplane.hosts;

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
class HostGroupRepository {
    private final NamedParameterJdbcTemplate jdbc;

    /** 创建命名参数 JDBC 入口，保持分组查询与变更参数化。 */
    HostGroupRepository(JdbcTemplate jdbc) { this.jdbc = new NamedParameterJdbcTemplate(jdbc); }

    /** 按稳定名称顺序返回全部分组，并只统计调用者可见主机。 */
    List<HostTypes.Group> list(Set<UUID> visibleHosts) {
        return jdbc.query(selectGroups(visibleHosts) + " ORDER BY g.name,g.id",
                new MapSqlParameterSource("visible", visibleHosts), HostGroupRepository::group);
    }

    /** 读取指定分组及按可见范围统计的成员数。 */
    HostTypes.Group find(UUID groupId, Set<UUID> visibleHosts) {
        return jdbc.query(selectGroups(visibleHosts) + " WHERE g.id=:id", id(groupId).addValue("visible", visibleHosts),
                HostGroupRepository::group).stream()
                .findFirst().orElseThrow(HostValidation::missing);
    }

    /** 锁定分组行，使成员调整、重命名和删除遵循同一串行边界。 */
    void lock(UUID groupId) {
        List<UUID> matches = jdbc.query("SELECT id FROM host_groups WHERE id=:id FOR UPDATE", id(groupId),
                (row, rowNumber) -> row.getObject("id", UUID.class));
        if (matches.isEmpty()) throw HostValidation.missing();
    }

    /** 保存去除两端空白的分组名称。 */
    void insert(UUID groupId, String name) {
        jdbc.update("INSERT INTO host_groups(id,name) VALUES(:id,:name)", id(groupId).addValue("name", name.strip()));
    }

    /** 使用请求版本更新分组并递增版本，未命中时抛出冲突。 */
    void update(UUID groupId, HostTypes.GroupUpdate request) {
        int changed = jdbc.update("UPDATE host_groups SET name=:name,version=version+1,updated_at=CURRENT_TIMESTAMP"
                + " WHERE id=:id AND version=:version", id(groupId).addValue("name", request.name().strip())
                .addValue("version", request.version()));
        if (changed != 1) throw HostValidation.conflict();
    }

    /** 要求分组没有有效成员，再按版本条件删除。 */
    void delete(UUID groupId, long version) {
        Long members = jdbc.queryForObject("SELECT COUNT(*) FROM hosts WHERE group_id=:id AND deleted_at IS NULL",
                id(groupId), Long.class);
        if (members != 0) throw HostValidation.conflict();
        if (jdbc.update("DELETE FROM host_groups WHERE id=:id AND version=:version", id(groupId).addValue("version", version)) != 1) {
            throw HostValidation.conflict();
        }
    }

    /** 构造分组标识的命名参数绑定。 */
    private static MapSqlParameterSource id(UUID groupId) { return new MapSqlParameterSource("id", groupId); }

    /** 生成分组与可见成员数量投影，空授权集合显式不计入任何主机。 */
    private static String selectGroups(Set<UUID> visibleHosts) {
        String scope = visibleHosts.isEmpty() ? "FALSE" : "h.id IN (:visible)";
        return "SELECT g.*, (SELECT COUNT(*) FROM hosts h WHERE h.group_id=g.id AND h.deleted_at IS NULL AND "
                + scope + ") AS member_count FROM host_groups g";
    }

    /** 将数据库分组元数据及成员数量映射为公开视图。 */
    private static HostTypes.Group group(ResultSet row, int rowNumber) throws SQLException {
        return new HostTypes.Group(row.getObject("id", UUID.class), row.getString("name"), row.getLong("member_count"),
                row.getLong("version"), row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant());
    }
}
