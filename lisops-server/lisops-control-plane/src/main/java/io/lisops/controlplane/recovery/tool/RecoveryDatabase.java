package io.lisops.controlplane.recovery.tool;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.controlplane.audit.mapper.AuditMapper;
import io.lisops.controlplane.audit.repository.AuditRepository;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.audit.service.impl.AuditWriterImpl;
import io.lisops.controlplane.configuration.ControlPlaneMybatisConfiguration;
import io.lisops.controlplane.identity.validation.PasswordHasher;
import io.lisops.contracts.EntityId;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.managed.ManagedTransactionFactory;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** 在停流恢复事务中隔离旧身份、修复连接高水位并核对重新证明范围。 */
final class RecoveryDatabase {
    /** 禁止实例化只提供静态规则与类型定义的工具容器。 */
    private RecoveryDatabase() {}

    /**
     * 使用迁移身份建立限定 schema 的非自动提交 PostgreSQL 连接，初始化失败及时关闭。
     *
     * @return 限定目标 schema 且关闭自动提交的 PostgreSQL 恢复连接，调用方负责关闭
     * @throws SQLException 建立连接、设置 schema 或关闭自动提交失败
     * @throws IllegalArgumentException 连接 URL 不是 PostgreSQL 地址，或 schema 名称不合法
     */
    static Connection connect() throws SQLException {
        String url = RecoveryTool.environment("LISOPS_DB_URL");
        String schema = RecoveryTool.environment("LISOPS_DB_SCHEMA");
        if (!url.startsWith("jdbc:postgresql://") || !schema.matches("[a-z][a-z0-9_]{0,62}")) throw invalid();
        Connection connection = DriverManager.getConnection(url, RecoveryTool.environment("LISOPS_DB_MIGRATION_USERNAME"),
                RecoveryTool.environment("LISOPS_DB_MIGRATION_PASSWORD"));
        try {
            connection.setSchema(schema);
            connection.setAutoCommit(false);
            return connection;
        } catch (SQLException failure) {
            try { connection.close(); } catch (SQLException closingFailure) { failure.addSuppressed(closingFailure); }
            throw failure;
        }
    }

    /**
     * 使用独立自动提交连接协调雪花节点，不把节点租约写入恢复业务事务。
     *
     * @return 需要在恢复命令结束时关闭的统一发号组件
     * @throws IllegalArgumentException 连接或 schema 输入不合法
     */
    static SnowflakeIds snowflakeIds() {
        String url = RecoveryTool.environment("LISOPS_DB_URL");
        String schema = RecoveryTool.environment("LISOPS_DB_SCHEMA");
        if (!url.startsWith("jdbc:postgresql://") || !schema.matches("[a-z][a-z0-9_]{0,62}")) throw invalid();
        var source = new DriverManagerDataSource(url, RecoveryTool.environment("LISOPS_DB_MIGRATION_USERNAME"),
                RecoveryTool.environment("LISOPS_DB_MIGRATION_PASSWORD"));
        source.setSchema(schema);
        return new SnowflakeIds(source);
    }

    /**
     * 从 BIGINT 列读取可空实体身份，不能把 SQL NULL 变成零。
     *
     * @param row 当前查询结果
     * @param column 固定查询列名
     * @return 当前实体身份；SQL NULL 时返回 null
     * @throws SQLException 数据库读取失败
     */
    private static EntityId entityId(java.sql.ResultSet row, String column) throws SQLException {
        long value = row.getLong(column);
        return row.wasNull() ? null : new EntityId(value);
    }

    /**
     * 禁用旧恢复代际账户并撤销其探针，防止备份中的身份重新获得权威。
     *
     * @param connection 已限定目标 schema 且关闭自动提交的恢复 JDBC 连接
     * @param generation 目标身份或证明绑定的恢复代际
     */
    static void isolate(Connection connection, String generation) {
        jdbc(connection).update("""
                UPDATE iam_users SET enabled=false,authentication_version=authentication_version+1,
                permission_version=permission_version+1,updated_at=clock_timestamp() WHERE recovery_generation<>?
                """, generation);
        jdbc(connection).update("""
                UPDATE agents SET status='REVOKED',revoked_at=COALESCE(revoked_at,clock_timestamp()),
                disconnect_reason='RECOVERY_ISOLATED',updated_at=clock_timestamp() WHERE recovery_generation<>?
                """,generation);
    }

    /**
     * 锁定分配器并消耗一个高于可信高水位的序号，修复与审计共享恢复事务。
     *
     * @param connection 已限定目标 schema 且关闭自动提交的恢复 JDBC 连接
     * @param manifest 当前操作已验证或待签署的恢复清单
     * @param ids 通过独立数据库租约协调的统一雪花发号器
     * @throws SQLException 无法确认当前连接的事务模式
     * @throws IllegalArgumentException 没有事务、持久化高水位不可用，或新下界无法安全超过既有高水位
     */
    static void repairEpochFloor(Connection connection, JsonNode manifest, SnowflakeIds ids) throws SQLException {
        requireTransaction(connection);
        long highWater=manifest.path("epochHighWaterH").longValue();
        JdbcTemplate jdbc=jdbc(connection);
        Long current=jdbc.queryForObject("SELECT high_water FROM agent_epoch_allocator WHERE singleton_id=1 FOR UPDATE",Long.class);
        if (current==null || highWater<0 || highWater>=9007199254740991L) throw invalid();
        long repaired=Math.max(current,highWater);
        if (repaired>=9007199254740991L) throw invalid();
        long firstNewToken=repaired+1;
        jdbc.update("UPDATE agent_epoch_allocator SET high_water=? WHERE singleton_id=1",firstNewToken);
        if (firstNewToken<=highWater) throw invalid();
        audit(jdbc, ids).event("recovery-operator","agent:epoch-floor-repair",manifest.path("manifestId").textValue(),"SUCCESS");
    }

    /**
     * 要求持久化分配器已严格超过清单高水位，禁止未修复时开放业务。
     *
     * @param connection 已限定目标 schema 且关闭自动提交的恢复 JDBC 连接
     * @param manifest 当前操作已验证或待签署的恢复清单
     * @throws SQLException 无法确认当前连接的事务模式
     * @throws IllegalArgumentException 没有事务，或数据库下界未严格超过清单高水位
     */
    static void requireEpochFloor(Connection connection, JsonNode manifest) throws SQLException {
        requireTransaction(connection);
        Long current=jdbc(connection).queryForObject("SELECT high_water FROM agent_epoch_allocator WHERE singleton_id=1 FOR UPDATE",Long.class);
        if (current==null || current<=manifest.path("epochHighWaterH").longValue()) throw invalid();
    }

    /**
     * 首次激活仅允许用户表为空，避免对现有身份套用首次初始化。
     *
     * @param connection 已限定目标 schema 且关闭自动提交的恢复 JDBC 连接
     * @throws IllegalArgumentException 首次激活时用户表并非空表
     */
    static void requireEmpty(Connection connection) {
        if (jdbc(connection).queryForObject("SELECT count(*) FROM iam_users", Long.class) != 0) throw invalid();
    }

    /**
     * 按签名范围重置账户密码和代际，恢复明确证明的角色与主机授权。
     *
     * @param connection 已限定目标 schema 且关闭自动提交的恢复 JDBC 连接
     * @param manifest 当前操作已验证或待签署的恢复清单
     * @param userId 目标用户的唯一标识
     * @param ids 通过独立数据库租约协调的统一雪花发号器
     * @throws SQLException 无法确认当前连接的事务模式
     */
    static void reproveAccount(Connection connection, JsonNode manifest, EntityId userId, SnowflakeIds ids) throws SQLException {
        requireTransaction(connection);
        RecoveryProofs proofs = RecoveryProofs.parse(manifest);
        RecoveryProofs.Account account = proofs.account(userId);
        JdbcTemplate jdbc = jdbc(connection);
        Map<String, EntityId> roles = roleIds(jdbc, account.roleCodes());
        String hash = new PasswordHasher().hash(RecoveryTool.environment("LISOPS_RECOVERY_REPROVE_PASSWORD"));
        updateAccount(jdbc, userId, proofs.generation(), hash);
        replaceRoles(jdbc, account, roles, proofs, ids);
        restoreGrants(jdbc, proofs, account, roles, ids);
        audit(jdbc, ids).event("recovery-operator", "identity:reprove", manifestTarget(manifest, userId), "SUCCESS");
    }

    /**
     * 开放业务前逐项比对实际账户、动作和主机授权，范围必须与签名证明完全一致。
     *
     * @param connection 已限定目标 schema 且关闭自动提交的恢复 JDBC 连接
     * @param manifest 当前操作已验证或待签署的恢复清单
     * @throws SQLException 无法确认当前连接的事务模式
     */
    static void requireReproved(Connection connection, JsonNode manifest) throws SQLException {
        requireTransaction(connection);
        RecoveryProofs proofs = RecoveryProofs.parse(manifest);
        JdbcTemplate jdbc = jdbc(connection);
        requireAccountScope(jdbc, proofs);
        for (RecoveryProofs.Account account : proofs.accounts().values()) requireAccountProof(jdbc, account, proofs);
        requireGrantProofs(jdbc, proofs);
    }

    /**
     * 仅为存在且未删除的账户设置新密码、代际和认证版本。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param userId 目标用户的唯一标识
     * @param generation 目标身份或证明绑定的恢复代际
     * @param hash 已经按平台策略生成的密码摘要
     * @throws IllegalArgumentException 目标账户不存在或已经删除
     */
    private static void updateAccount(JdbcTemplate jdbc, EntityId userId, String generation, String hash) {
        int changed = jdbc.update("""
                UPDATE iam_users SET password_hash=?,recovery_generation=?,enabled=true,
                authentication_version=authentication_version+1,permission_version=permission_version+1,
                login_failures=0,locked_until=NULL,updated_at=clock_timestamp() WHERE id=? AND deleted_at IS NULL
                """, hash, generation, userId.value());
        if (changed != 1) throw invalid();
    }

    /**
     * 按证明重建账户角色与角色动作，每个角色重证均记录审计。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param account 清单中指定账户及其完整角色范围的证明
     * @param roles 由角色编码映射到数据库角色标识的已锁定集合
     * @param proofs 已经解析并冻结的账户、角色和主机授权恢复范围
     * @param ids 通过独立数据库租约协调的统一雪花发号器
     */
    private static void replaceRoles(JdbcTemplate jdbc, RecoveryProofs.Account account,
                                     Map<String, EntityId> roles, RecoveryProofs proofs, SnowflakeIds ids) {
        jdbc.update("DELETE FROM iam_user_roles WHERE user_id=?", account.userId().value());
        for (Map.Entry<String, EntityId> role : roles.entrySet()) {
            jdbc.update("DELETE FROM iam_role_actions WHERE role_id=?", role.getValue().value());
            for (String action : proofs.role(role.getKey()).actions()) {
                jdbc.update("INSERT INTO iam_role_actions(role_id,action) VALUES (?,?)", role.getValue().value(), action);
            }
            jdbc.update("INSERT INTO iam_user_roles(user_id,role_id) VALUES (?,?)", account.userId().value(), role.getValue().value());
            audit(jdbc, ids).event("recovery-operator", "role:reprove", role.getValue().toString(), "SUCCESS");
        }
    }

    /**
     * 只恢复该账户直接持有或经已证明角色持有的签名授权。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param proofs 已经解析并冻结的账户、角色和主机授权恢复范围
     * @param account 清单中指定账户及其完整角色范围的证明
     * @param roles 由角色编码映射到数据库角色标识的已锁定集合
     * @param ids 通过独立数据库租约协调的统一雪花发号器
     */
    private static void restoreGrants(JdbcTemplate jdbc, RecoveryProofs proofs, RecoveryProofs.Account account,
                                      Map<String, EntityId> roles, SnowflakeIds ids) {
        Set<EntityId> selectedRoles = Set.copyOf(roles.values());
        for (RecoveryProofs.Grant grant : proofs.grants()) {
            if (account.userId().equals(grant.userId()) || grant.roleId() != null && selectedRoles.contains(grant.roleId())) {
                restoreGrant(jdbc, grant, proofs.generation(), ids);
            }
        }
    }

    /**
     * 核对有效主机后推进授权代际，无法更新时要求已有记录精确匹配。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param grant 清单中指定主机授权、目标及授权标识的证明
     * @param generation 目标身份或证明绑定的恢复代际
     * @param ids 通过独立数据库租约协调的统一雪花发号器
     */
    private static void restoreGrant(JdbcTemplate jdbc, RecoveryProofs.Grant grant, String generation, SnowflakeIds ids) {
        requireActiveHost(jdbc, grant.hostId());
        int changed = jdbc.update("UPDATE host_grants SET recovery_generation=? WHERE id=? AND host_id=? AND "
                + targetPredicate(grant) + " AND recovery_generation<>?", generation, grant.grantId().value(), grant.hostId().value(),
                (grant.userId() != null ? grant.userId() : grant.roleId()).value(), generation);
        if (changed == 1) audit(jdbc, ids).event("recovery-operator", "host:reprove", grant.grantId().toString(), "SUCCESS");
        else requireCurrentGrant(jdbc, grant, generation);
    }

    /**
     * 核对已恢复授权的标识、目标类型、主机与代际，防止相同标识被改绑。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param grant 清单中指定主机授权、目标及授权标识的证明
     * @param generation 目标身份或证明绑定的恢复代际
     * @throws IllegalArgumentException 已有授权的标识、目标、主机或恢复代际与证明不一致
     */
    private static void requireCurrentGrant(JdbcTemplate jdbc, RecoveryProofs.Grant grant, String generation) {
        Long matching = jdbc.queryForObject("SELECT count(*) FROM host_grants WHERE id=? AND host_id=? AND "
                + targetPredicate(grant) + " AND recovery_generation=?", Long.class, grant.grantId().value(), grant.hostId().value(),
                (grant.userId() != null ? grant.userId() : grant.roleId()).value(), generation);
        if (matching != 1) throw invalid();
    }

    /**
     * 要求全部启用账户恰好等于清单范围，且均属于当前恢复代际。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param proofs 已经解析并冻结的账户、角色和主机授权恢复范围
     * @throws IllegalArgumentException 有效账户集合或账户恢复代际与清单证明不一致
     */
    private static void requireAccountScope(JdbcTemplate jdbc, RecoveryProofs proofs) {
        Set<EntityId> enabled = new HashSet<>(jdbc.query("""
                SELECT id,recovery_generation FROM iam_users WHERE enabled=true AND deleted_at IS NULL
                """, (row, index) -> {
                    if (!proofs.generation().equals(row.getString("recovery_generation"))) throw invalid();
                    return entityId(row, "id");
                }));
        if (!enabled.equals(proofs.accounts().keySet())) throw invalid();
    }

    /**
     * 逐项比对账户角色和角色动作集合，拒绝多授予或少恢复。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param account 清单中指定账户及其完整角色范围的证明
     * @param proofs 已经解析并冻结的账户、角色和主机授权恢复范围
     * @throws IllegalArgumentException 账户实际角色或角色动作集合与清单证明不一致
     */
    private static void requireAccountProof(JdbcTemplate jdbc, RecoveryProofs.Account account, RecoveryProofs proofs) {
        Set<String> actualRoles = new HashSet<>(jdbc.queryForList("""
                SELECT r.code FROM iam_user_roles ur JOIN iam_roles r ON r.id=ur.role_id WHERE ur.user_id=?
                """, String.class, account.userId().value()));
        if (!actualRoles.equals(account.roleCodes())) throw invalid();
        Map<String, EntityId> roles = roleIds(jdbc, account.roleCodes());
        for (Map.Entry<String, EntityId> role : roles.entrySet()) {
            Set<String> actualActions = new HashSet<>(jdbc.queryForList(
                    "SELECT action FROM iam_role_actions WHERE role_id=?", String.class, role.getValue().value()));
            if (!actualActions.equals(proofs.role(role.getKey()).actions())) throw invalid();
        }
    }

    /**
     * 要求当前代际全部主机授权与证明一致，且角色授权有已恢复账户承接。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param proofs 已经解析并冻结的账户、角色和主机授权恢复范围
     * @throws IllegalArgumentException 当前代际授权范围不一致，或角色授权没有已证明账户承接
     */
    private static void requireGrantProofs(JdbcTemplate jdbc, RecoveryProofs proofs) {
        if (!currentGrants(jdbc, proofs.generation()).equals(proofs.grants())) throw invalid();
        Set<EntityId> selectedRoles = assignedRoleIds(jdbc, proofs.accounts().keySet());
        for (RecoveryProofs.Grant grant : proofs.grants()) {
            requireActiveHost(jdbc, grant.hostId());
            if (grant.roleId() != null && !selectedRoles.contains(grant.roleId())) throw invalid();
        }
    }

    /**
     * 读取当前恢复代际的全部主机授权，供集合等价核对。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param generation 目标身份或证明绑定的恢复代际
     * @return 指定恢复代际中的完整主机授权集合；没有授权时为空集合
     */
    private static Set<RecoveryProofs.Grant> currentGrants(JdbcTemplate jdbc, String generation) {
        return new HashSet<>(jdbc.query("SELECT id,host_id,user_id,role_id FROM host_grants WHERE recovery_generation=?",
                (row, index) -> new RecoveryProofs.Grant(entityId(row, "id"), entityId(row, "host_id"),
                        entityId(row, "user_id"), entityId(row, "role_id")), generation));
    }

    /**
     * 汇总已证明账户当前实际持有的角色标识。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param users 已经重新证明的账户标识集合
     * @return 该账户或证明范围实际持有的去重角色标识集合；没有角色时为空集合
     */
    private static Set<EntityId> assignedRoleIds(JdbcTemplate jdbc, Set<EntityId> users) {
        Set<EntityId> roleIds = new HashSet<>();
        for (EntityId userId : users) roleIds.addAll(jdbc.query("SELECT role_id FROM iam_user_roles WHERE user_id=?", (row, index) -> entityId(row, "role_id"), userId.value()));
        return roleIds;
    }

    /**
     * 锁定并解析角色编码，要求每个证明角色在数据库中唯一存在。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param codes 需要在数据库中解析并锁定的角色编码集合
     * @return 由已校验角色编码到唯一数据库角色标识的映射；输入为空时为空映射
     * @throws IllegalArgumentException 清单中的角色编码无法唯一匹配数据库角色
     */
    private static Map<String, EntityId> roleIds(JdbcTemplate jdbc, Set<String> codes) {
        Map<String, EntityId> roles = new HashMap<>();
        for (String code : codes) {
            var matches = jdbc.query("SELECT id FROM iam_roles WHERE code=? FOR UPDATE", (row, index) -> entityId(row, "id"), code);
            if (matches.size() != 1) throw invalid();
            roles.put(code, matches.getFirst());
        }
        return roles;
    }

    /**
     * 锁住仍有效的主机记录，防止恢复授权与主机删除交错。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param hostId 目标主机资产的唯一标识
     * @throws IllegalArgumentException 证明引用的主机不存在或已经删除
     */
    private static void requireActiveHost(JdbcTemplate jdbc, EntityId hostId) {
        if (jdbc.queryForList("SELECT id FROM hosts WHERE id=? AND deleted_at IS NULL FOR SHARE", Long.class, hostId.value()).size() != 1) throw invalid();
    }

    /**
     * 拒绝自动提交连接，确保恢复步骤具备统一回滚边界。
     *
     * @param connection 已限定目标 schema 且关闭自动提交的恢复 JDBC 连接
     * @throws SQLException 无法读取当前连接的自动提交状态
     * @throws IllegalArgumentException 恢复连接仍处于自动提交模式
     */
    private static void requireTransaction(Connection connection) throws SQLException {
        if (connection.getAutoCommit()) throw invalid();
    }

    /**
     * 按用户或角色授权选择固定 SQL 条件，保证另一目标字段为空。
     *
     * @param grant 清单中指定主机授权、目标及授权标识的证明
     * @return 严格二选一匹配用户或角色授权目标的固定 SQL 条件
     */
    private static String targetPredicate(RecoveryProofs.Grant grant) {
        return grant.userId() != null ? "user_id=? AND role_id IS NULL" : "role_id=? AND user_id IS NULL";
    }

    /**
     * 将现有恢复连接包装为 JDBC 模板，保持所有操作使用同一事务连接。
     *
     * @param connection 已限定目标 schema 且关闭自动提交的恢复 JDBC 连接
     * @return 共用现有恢复连接且不主动关闭该连接的 JDBC 模板
     */
    private static JdbcTemplate jdbc(Connection connection) { return new JdbcTemplate(new SingleConnectionDataSource(connection, true)); }
    /**
     * 为当前恢复连接创建 UTC 审计写入器，审计随恢复事务一起提交。
     *
     * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
     * @param ids 通过独立数据库租约协调的统一雪花发号器
     * @return 使用当前恢复连接且不主动提交、回滚或关闭连接的审计写入器
     */
    private static AuditWriter audit(JdbcTemplate jdbc, SnowflakeIds ids) {
        var transactions=new ManagedTransactionFactory();
        var properties=new Properties(); properties.setProperty("closeConnection","false");
        transactions.setProperties(properties);
        var configuration=new MybatisConfiguration();
        new ControlPlaneMybatisConfiguration().uuidTypeHandler().customize(configuration);
        configuration.setEnvironment(new Environment("external-recovery",transactions,jdbc.getDataSource()));
        configuration.addMapper(AuditMapper.class);
        var sessions=new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
        // ManagedTransaction 的 commit/rollback 均不触碰外部恢复连接，最终裁决仍属于调用者。
        return new AuditWriterImpl(new AuditRepository(sessions.getMapper(AuditMapper.class)),Clock.systemUTC(), ids);
    }
    /**
     * 组合清单与账户标识，使重新证明审计可关联到签名恢复范围。
     *
     * @param manifest 当前操作已验证或待签署的恢复清单
     * @param userId 目标用户的唯一标识
     * @return 由清单标识与账户标识组成的固定审计目标
     */
    private static String manifestTarget(JsonNode manifest, EntityId userId) { return RecoveryManifest.text(manifest, "manifestId") + "/" + userId; }
    /**
     * 对证明与隔离数据库范围不一致返回固定拒绝错误。
     *
     * @return 表示当前身份、资源状态或证明范围无效的异常对象，由调用方决定何时抛出
     */
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Recovery proof does not match the isolated database scope"); }
}
