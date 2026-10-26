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

@Repository
class HostGroupRepository {
    private final NamedParameterJdbcTemplate jdbc;

    HostGroupRepository(JdbcTemplate jdbc) { this.jdbc = new NamedParameterJdbcTemplate(jdbc); }

    List<HostTypes.Group> list(Set<UUID> visibleHosts) {
        return jdbc.query(selectGroups(visibleHosts) + " ORDER BY g.name,g.id",
                new MapSqlParameterSource("visible", visibleHosts), HostGroupRepository::group);
    }

    HostTypes.Group find(UUID groupId, Set<UUID> visibleHosts) {
        return jdbc.query(selectGroups(visibleHosts) + " WHERE g.id=:id", id(groupId).addValue("visible", visibleHosts),
                HostGroupRepository::group).stream()
                .findFirst().orElseThrow(HostValidation::missing);
    }

    void lock(UUID groupId) {
        List<UUID> matches = jdbc.query("SELECT id FROM host_groups WHERE id=:id FOR UPDATE", id(groupId),
                (row, rowNumber) -> row.getObject("id", UUID.class));
        if (matches.isEmpty()) throw HostValidation.missing();
    }

    void insert(UUID groupId, String name) {
        jdbc.update("INSERT INTO host_groups(id,name) VALUES(:id,:name)", id(groupId).addValue("name", name.strip()));
    }

    void update(UUID groupId, HostTypes.GroupUpdate request) {
        int changed = jdbc.update("UPDATE host_groups SET name=:name,version=version+1,updated_at=CURRENT_TIMESTAMP"
                + " WHERE id=:id AND version=:version", id(groupId).addValue("name", request.name().strip())
                .addValue("version", request.version()));
        if (changed != 1) throw HostValidation.conflict();
    }

    void delete(UUID groupId, long version) {
        Long members = jdbc.queryForObject("SELECT COUNT(*) FROM hosts WHERE group_id=:id AND deleted_at IS NULL",
                id(groupId), Long.class);
        if (members != 0) throw HostValidation.conflict();
        if (jdbc.update("DELETE FROM host_groups WHERE id=:id AND version=:version", id(groupId).addValue("version", version)) != 1) {
            throw HostValidation.conflict();
        }
    }

    private static MapSqlParameterSource id(UUID groupId) { return new MapSqlParameterSource("id", groupId); }

    private static String selectGroups(Set<UUID> visibleHosts) {
        String scope = visibleHosts.isEmpty() ? "FALSE" : "h.id IN (:visible)";
        return "SELECT g.*, (SELECT COUNT(*) FROM hosts h WHERE h.group_id=g.id AND h.deleted_at IS NULL AND "
                + scope + ") AS member_count FROM host_groups g";
    }

    private static HostTypes.Group group(ResultSet row, int rowNumber) throws SQLException {
        return new HostTypes.Group(row.getObject("id", UUID.class), row.getString("name"), row.getLong("member_count"),
                row.getLong("version"), row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant());
    }
}
