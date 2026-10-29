package io.lisops.controlplane.hosts.repository;

import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.validation.HostValidation;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** 持久化当前恢复代际的主机授权，并推进受影响账户的权限版本。 */
@Repository
public class HostGrantRepository {
    private final NamedParameterJdbcTemplate jdbc;

    /**
     * 将 JDBC 封装为命名参数入口，绑定所有授权请求数据。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     */
    HostGrantRepository(JdbcTemplate jdbc) { this.jdbc = new NamedParameterJdbcTemplate(jdbc); }

    /**
     * 按主机与恢复代际读取授权，避免恢复前的授权重新生效。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param generation 目标身份或证明绑定的恢复代际
     * @return 当前代际主机授权列表；未授予任何目标时为空列表
     */
    public List<HostTypes.Grant> list(UUID hostId, String generation) {
        return jdbc.query("SELECT id,host_id,user_id,role_id,created_by,created_at FROM host_grants"
                + " WHERE host_id=:hostId AND recovery_generation=:generation ORDER BY created_at,id",
                new MapSqlParameterSource("hostId", hostId).addValue("generation", generation), HostGrantRepository::grant);
    }

    /**
     * 保存用户或角色的主机授权及创建主体。
     *
     * @param grant 当前代际下用户或角色拥有的主机授权记录
     * @param generation 目标身份或证明绑定的恢复代际
     */
    public void insert(HostTypes.Grant grant, String generation) {
        jdbc.update("INSERT INTO host_grants(id,host_id,user_id,role_id,recovery_generation,created_by)"
                + " VALUES(:id,:hostId,:userId,:roleId,:generation,:actorId)",
                new MapSqlParameterSource("id", grant.id()).addValue("hostId", grant.hostId())
                        .addValue("userId", grant.userId()).addValue("roleId", grant.roleId())
                        .addValue("generation", generation).addValue("actorId", grant.createdBy()));
    }

    /**
     * 按标识与恢复代际删除授权，未命中时返回未找到。
     *
     * @param grantId 目标主机授权记录的唯一标识
     * @param generation 目标身份或证明绑定的恢复代际
     * @throws io.lisops.foundation.http.ApiException 目标授权不存在或不属于当前恢复代际
     */
    public void delete(UUID grantId, String generation) {
        int changed = jdbc.update("DELETE FROM host_grants WHERE id=:id AND recovery_generation=:generation",
                new MapSqlParameterSource("id", grantId).addValue("generation", generation));
        if (changed != 1) throw HostValidation.missing();
    }

    /**
     * 要求用户与角色二选一，并校验目标账户可用或角色存在。
     *
     * @param request 用户和角色二选一的主机授权目标
     * @param generation 目标身份或证明绑定的恢复代际
     * @throws io.lisops.foundation.http.ApiException 授权目标用户或角色不存在，或目标类型没有严格二选一
     */
    public void validateTarget(HostTypes.GrantCreate request, String generation) {
        if ((request.userId() == null) == (request.roleId() == null)) throw HostValidation.invalid();
        boolean userGrant = request.userId() != null;
        String query = userGrant ? "SELECT COUNT(*) FROM iam_users WHERE id=:id AND enabled=TRUE AND recovery_generation=:generation"
                : "SELECT COUNT(*) FROM iam_roles WHERE id=:id";
        MapSqlParameterSource parameters = new MapSqlParameterSource("id", userGrant ? request.userId() : request.roleId())
                .addValue("generation", generation);
        if (jdbc.queryForObject(query, parameters, Long.class) != 1) throw HostValidation.missing();
    }

    /**
     * 推进直接获授权用户或角色成员的权限版本。
     *
     * @param grant 当前代际下用户或角色拥有的主机授权记录
     */
    public void advancePermissions(HostTypes.Grant grant) {
        String where = grant.userId() != null ? "id=:id"
                : "id IN (SELECT user_id FROM iam_user_roles WHERE role_id=:id)";
        jdbc.update("UPDATE iam_users SET permission_version=permission_version+1,updated_at=CURRENT_TIMESTAMP WHERE " + where,
                new MapSqlParameterSource("id", grant.userId() != null ? grant.userId() : grant.roleId()));
    }

    /**
     * 将数据库授权行映射为公开授权记录。
     *
     * @param row 当前 JDBC 查询返回的数据库行
     * @param rowNumber JDBC 行映射回调传入的行序号，本映射不依赖该值
     * @return 属于当前恢复代际的显式主机授权记录
     * @throws SQLException 读取当前数据库行的字段、数组或时间失败
     */
    private static HostTypes.Grant grant(ResultSet row, int rowNumber) throws SQLException {
        return new HostTypes.Grant(row.getObject("id", UUID.class), row.getObject("host_id", UUID.class),
                row.getObject("user_id", UUID.class), row.getObject("role_id", UUID.class),
                row.getObject("created_by", UUID.class), row.getTimestamp("created_at").toInstant());
    }
}
