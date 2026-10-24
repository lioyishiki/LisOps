package io.lisops.controlplane.hosts;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class HostGrantRepository {
    private final NamedParameterJdbcTemplate jdbc;

    HostGrantRepository(JdbcTemplate jdbc) { this.jdbc = new NamedParameterJdbcTemplate(jdbc); }

    List<HostTypes.Grant> list(UUID hostId, String generation) {
        return jdbc.query("SELECT id,host_id,user_id,role_id,created_by,created_at FROM host_grants"
                + " WHERE host_id=:hostId AND recovery_generation=:generation ORDER BY created_at,id",
                new MapSqlParameterSource("hostId", hostId).addValue("generation", generation), HostGrantRepository::grant);
    }

    void insert(HostTypes.Grant grant, String generation) {
        jdbc.update("INSERT INTO host_grants(id,host_id,user_id,role_id,recovery_generation,created_by)"
                + " VALUES(:id,:hostId,:userId,:roleId,:generation,:actorId)",
                new MapSqlParameterSource("id", grant.id()).addValue("hostId", grant.hostId())
                        .addValue("userId", grant.userId()).addValue("roleId", grant.roleId())
                        .addValue("generation", generation).addValue("actorId", grant.createdBy()));
    }

    void delete(UUID grantId, String generation) {
        int changed = jdbc.update("DELETE FROM host_grants WHERE id=:id AND recovery_generation=:generation",
                new MapSqlParameterSource("id", grantId).addValue("generation", generation));
        if (changed != 1) throw HostValidation.missing();
    }

    void validateTarget(HostTypes.GrantCreate request, String generation) {
        if ((request.userId() == null) == (request.roleId() == null)) throw HostValidation.invalid();
        boolean userGrant = request.userId() != null;
        String query = userGrant ? "SELECT COUNT(*) FROM iam_users WHERE id=:id AND enabled=TRUE AND recovery_generation=:generation"
                : "SELECT COUNT(*) FROM iam_roles WHERE id=:id";
        MapSqlParameterSource parameters = new MapSqlParameterSource("id", userGrant ? request.userId() : request.roleId())
                .addValue("generation", generation);
        if (jdbc.queryForObject(query, parameters, Long.class) != 1) throw HostValidation.missing();
    }

    void advancePermissions(HostTypes.Grant grant) {
        String where = grant.userId() != null ? "id=:id"
                : "id IN (SELECT user_id FROM iam_user_roles WHERE role_id=:id)";
        jdbc.update("UPDATE iam_users SET permission_version=permission_version+1,updated_at=CURRENT_TIMESTAMP WHERE " + where,
                new MapSqlParameterSource("id", grant.userId() != null ? grant.userId() : grant.roleId()));
    }

    private static HostTypes.Grant grant(ResultSet row, int rowNumber) throws SQLException {
        return new HostTypes.Grant(row.getObject("id", UUID.class), row.getObject("host_id", UUID.class),
                row.getObject("user_id", UUID.class), row.getObject("role_id", UUID.class),
                row.getObject("created_by", UUID.class), row.getTimestamp("created_at").toInstant());
    }
}
