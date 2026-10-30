package io.lisops.controlplane.recovery.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** 验证恢复高水位修复和审计的原子性及业务开放前置条件。 */
class RecoveryEpochIntegrationTest {
    private String schema;
    private SnowflakeIds ids;
    /**
     * 为高水位恢复测试创建独立随机 schema 并迁移最新结构。
     *
     * @throws Exception 隔离数据库事务、恢复材料或审计查询操作失败
     */
    @BeforeEach void prepare() throws Exception {
        schema="p04_recovery_"+UUID.randomUUID().toString().replace("-","");
        try (var connection=connect();var statement=connection.createStatement()) { statement.execute("CREATE SCHEMA "+schema); }
        Flyway.configure().dataSource(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),required("LISOPS_TEST_DB_MIGRATION_PASSWORD"))
                .schemas(schema).defaultSchema(schema).load().migrate();
        var source = new DriverManagerDataSource(required("LISOPS_TEST_DB_URL"), required("LISOPS_TEST_DB_MIGRATION_USERNAME"), required("LISOPS_TEST_DB_MIGRATION_PASSWORD"));
        source.setSchema(schema);
        ids = new SnowflakeIds(source);
    }
    /**
     * 仅删除本测试创建的随机 schema。
     *
     * @throws Exception 隔离数据库事务、恢复材料或审计查询操作失败
     */
    @AfterEach void cleanup() throws Exception {
        if (ids != null) ids.close();
        if (schema!=null) try (var connection=connect();var statement=connection.createStatement()) { statement.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE"); }
    }
    /**
     * 验证修复消耗高于可信水位的序号，回滚同时撤销审计，修复本身不能代替身份重证。
     *
     * @throws Exception 隔离数据库事务、恢复材料或审计查询操作失败
     */
    @Test void trustedHighWaterRepairIsTransactionalAndCannotOpenBusinessByItself() throws Exception {
        var manifest=RecoverySigning.JSON.createObjectNode().put("manifestId",UUID.randomUUID().toString()).put("epochHighWaterH",100);
        try (var connection=transaction()) {
            try (var statement=connection.createStatement()) { statement.execute("UPDATE agent_epoch_allocator SET high_water=7"); }
            connection.commit();
            assertThatThrownBy(()->RecoveryDatabase.requireEpochFloor(connection,manifest)).isInstanceOf(IllegalArgumentException.class);
            RecoveryDatabase.repairEpochFloor(connection,manifest,ids);
            assertThat(highWater(connection)).isEqualTo(101);
            assertThat(audits(connection)).isEqualTo(1);
            connection.rollback();
            assertThat(highWater(connection)).isEqualTo(7);
            assertThat(audits(connection)).isZero();
            RecoveryDatabase.repairEpochFloor(connection,manifest,ids);connection.commit();
        }
        try (var connection=transaction()) {
            RecoveryDatabase.requireEpochFloor(connection,manifest);
            assertThat(highWater(connection)).isEqualTo(101);
            assertThatThrownBy(()->RecoveryDatabase.requireReproved(connection,manifest)).isInstanceOf(IllegalArgumentException.class);
        }
    }
    /**
     * 建立限定当前 schema 且关闭自动提交的恢复连接。
     *
     * @return 限定隔离 schema 且关闭自动提交的真实恢复连接，调用方负责关闭
     * @throws Exception 隔离数据库事务、恢复材料或审计查询操作失败
     */
    private Connection transaction() throws Exception { var connection=connect();connection.setSchema(schema);connection.setAutoCommit(false);return connection; }
    /**
     * 读取当前事务可见的持久化连接高水位。
     *
     * @param connection 已限定目标 schema 且关闭自动提交的恢复 JDBC 连接
     * @return 当前事务可见的分配器持久化高水位
     * @throws Exception 隔离数据库事务、恢复材料或审计查询操作失败
     */
    private long highWater(Connection connection) throws Exception {
        try (var statement=connection.createStatement();var row=statement.executeQuery("SELECT high_water FROM agent_epoch_allocator")) { row.next();return row.getLong(1); }
    }
    /**
     * 读取当前事务中的审计数量，验证与高水位同事务提交。
     *
     * @param connection 已限定目标 schema 且关闭自动提交的恢复 JDBC 连接
     * @return 当前事务可见的审计事件数量
     * @throws Exception 隔离数据库事务、恢复材料或审计查询操作失败
     */
    private long audits(Connection connection) throws Exception {
        try (var statement=connection.createStatement();var row=statement.executeQuery("SELECT count(*) FROM audit_events")) { row.next();return row.getLong(1); }
    }
    /**
     * 使用测试迁移身份建立真实 PostgreSQL 连接。
     *
     * @return 使用测试迁移身份的 PostgreSQL 连接，调用方负责关闭
     * @throws Exception 隔离数据库事务、恢复材料或审计查询操作失败
     */
    private Connection connect() throws Exception { return DriverManager.getConnection(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),required("LISOPS_TEST_DB_MIGRATION_PASSWORD")); }
    /**
     * 要求明确提供真实数据库集成测试输入。
     *
     * @param name 必须存在且非空白的环境变量名称
     * @return 指定必需测试环境变量的原始非空白值
     * @throws IllegalStateException 用例所需的环境变量未配置或为空白
     */
    private static String required(String name) { String configured=System.getenv(name);if (configured==null || configured.isBlank()) throw new IllegalStateException("Missing test environment: "+name);return configured; }
}
