package io.lisops.controlplane.hosts;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** 在显式可见主机范围内执行资产查询和乐观锁写入。 */
@Repository
class HostRepository {
    private static final String COLUMNS = "h.id,h.identifier,h.name,h.address,h.description,h.platform,"
            + "h.registration_status,h.group_id,h.version,h.created_at,h.updated_at";
    private static final RowMapper<HostTypes.Host> HOST_ROW = HostRepository::host;
    private final NamedParameterJdbcTemplate jdbc;

    /** 创建命名参数 JDBC 入口，统一资产字段绑定与条件更新。 */
    HostRepository(JdbcTemplate jdbc) { this.jdbc = new NamedParameterJdbcTemplate(jdbc); }

    /** 只读取尚未逻辑删除的主机资产。 */
    HostTypes.Host find(UUID hostId) {
        List<HostTypes.Host> matches = jdbc.query("SELECT " + COLUMNS
                + " FROM hosts h WHERE h.id=:id AND h.deleted_at IS NULL", id(hostId), HOST_ROW);
        return matches.stream().findFirst().orElseThrow(HostValidation::missing);
    }

    /** 按主机标识稳定顺序锁行，减少批量请求交错时的死锁风险。 */
    List<HostTypes.Host> lock(Collection<UUID> hostIds) {
        return jdbc.query("SELECT " + COLUMNS + " FROM hosts h WHERE h.id IN (:ids)"
                + " AND h.deleted_at IS NULL ORDER BY h.id FOR UPDATE", new MapSqlParameterSource("ids", hostIds), HOST_ROW);
    }

    /** 使用白名单排序、授权范围及同组过滤条件查询主机分页。 */
    HostTypes.Page<HostTypes.Host> page(HostTypes.HostFilter filter, Set<UUID> visibleHosts) {
        String sorting = HostValidation.sort(filter);
        MapSqlParameterSource parameters = filterParameters(filter, visibleHosts);
        String where = where(filter, visibleHosts);
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM hosts h " + where, parameters, Long.class);
        List<HostTypes.Host> hosts = jdbc.query("SELECT " + COLUMNS + " FROM hosts h " + where
                + " ORDER BY " + sorting + " LIMIT :limit OFFSET :offset", parameters, HOST_ROW);
        return new HostTypes.Page<>(hosts, total, filter.page(), filter.size());
    }

    /** 通过命名参数保存主机资料，注册状态使用数据库默认值。 */
    void insert(UUID hostId, HostTypes.HostCreate request) {
        jdbc.update("INSERT INTO hosts(id,identifier,name,address,description,platform,group_id)"
                + " VALUES(:id,:identifier,:name,:address,:description,:platform,:groupId)", fields(hostId, request));
    }

    /** 按版本更新未删除主机并递增版本，拒绝覆盖并发修改。 */
    void update(UUID hostId, HostTypes.HostUpdate request) {
        MapSqlParameterSource parameters = fields(hostId, request.fields()).addValue("version", request.version());
        int changed = jdbc.update("UPDATE hosts SET identifier=:identifier,name=:name,address=:address,"
                + "description=:description,platform=:platform,group_id=:groupId,version=version+1,"
                + "updated_at=CURRENT_TIMESTAMP WHERE id=:id AND version=:version AND deleted_at IS NULL", parameters);
        if (changed != 1) throw HostValidation.conflict();
    }

    /** 按版本逻辑删除主机，同时清空分组以释放成员关系。 */
    void delete(UUID hostId, long version) {
        int changed = jdbc.update("UPDATE hosts SET deleted_at=CURRENT_TIMESTAMP,updated_at=CURRENT_TIMESTAMP,"
                + "group_id=NULL,version=version+1 WHERE id=:id AND version=:version AND deleted_at IS NULL",
                id(hostId).addValue("version", version));
        if (changed != 1) throw HostValidation.conflict();
    }

    /** 按单个主机版本更新分组，任一冲突由上层事务回滚整批操作。 */
    void assignGroup(HostTypes.HostVersion host, UUID groupId) {
        int changed = jdbc.update("UPDATE hosts SET group_id=:groupId,version=version+1,updated_at=CURRENT_TIMESTAMP"
                + " WHERE id=:id AND version=:version AND deleted_at IS NULL",
                id(host.id()).addValue("version", host.version()).addValue("groupId", groupId));
        if (changed != 1) throw HostValidation.conflict();
    }

    /** 组合固定结构的过滤条件，空授权集合显式拒绝匹配所有主机。 */
    private static String where(HostTypes.HostFilter filter, Set<UUID> visibleHosts) {
        String clauses = "WHERE h.deleted_at IS NULL " + (visibleHosts.isEmpty() ? "AND FALSE" : "AND h.id IN (:visible)");
        if (filter.groupId() != null) clauses += " AND h.group_id=:groupId";
        if (filter.name() != null && !filter.name().isBlank()) clauses += " AND POSITION(LOWER(:name) IN LOWER(h.name))>0";
        if (filter.status() != null) clauses += " AND h.registration_status=:status";
        return clauses;
    }

    /** 绑定资源范围、过滤值和分页偏移，避免拼接用户输入。 */
    private static MapSqlParameterSource filterParameters(HostTypes.HostFilter filter, Set<UUID> visibleHosts) {
        return new MapSqlParameterSource().addValue("visible", visibleHosts).addValue("groupId", filter.groupId())
                .addValue("name", filter.name()).addValue("status", filter.status() == null ? null : filter.status().name())
                .addValue("limit", filter.size()).addValue("offset", (filter.page() - 1) * filter.size());
    }

    /** 将主机请求转换为命名参数，并统一名称空白与描述空值。 */
    private static MapSqlParameterSource fields(UUID hostId, HostTypes.HostCreate request) {
        return id(hostId).addValue("identifier", request.identifier()).addValue("name", request.name().strip())
                .addValue("address", request.address()).addValue("description", request.description() == null ? "" : request.description())
                .addValue("platform", request.platform().name()).addValue("groupId", request.groupId());
    }

    /** 构造主机标识的命名参数绑定。 */
    private static MapSqlParameterSource id(UUID hostId) { return new MapSqlParameterSource("id", hostId); }

    /** 将数据库主机记录映射为带版本及时间信息的公开视图。 */
    private static HostTypes.Host host(ResultSet row, int rowNumber) throws SQLException {
        return new HostTypes.Host(row.getObject("id", UUID.class), row.getString("identifier"), row.getString("name"),
                row.getString("address"), row.getString("description"), HostTypes.Platform.valueOf(row.getString("platform")),
                HostTypes.RegistrationStatus.valueOf(row.getString("registration_status")), row.getObject("group_id", UUID.class),
                row.getLong("version"), row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant());
    }
}
