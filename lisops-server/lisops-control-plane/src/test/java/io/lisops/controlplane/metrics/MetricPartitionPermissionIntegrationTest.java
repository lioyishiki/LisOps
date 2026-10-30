package io.lisops.controlplane.metrics;

import io.lisops.controlplane.metrics.mapper.MetricReceiptMapper;
import io.lisops.controlplane.metrics.repository.MetricReceiptRepository;
import io.lisops.controlplane.metrics.service.MetricDimensionRegistry;
import io.lisops.controlplane.metrics.service.impl.MetricIdentityGuard;
import io.lisops.controlplane.support.MybatisPersistenceTestSupport;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.persistence.SchemaMigrator;
import java.sql.Connection;
import java.sql.Date;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** 以独立迁移、运行和旁观角色在真实 PostgreSQL 复验受限分区维护权限。 */
@EnabledIfEnvironmentVariable(named="LISOPS_METRIC_PARTITION_TEST_JDBC_URL",matches="jdbc:postgresql:.*")
class MetricPartitionPermissionIntegrationTest {
    private final String suffix=UUID.randomUUID().toString().replace("-","");
    private final String schema="partition_test_"+suffix;
    private final String migrationRole="partition_migration_"+suffix;
    private final String runtimeRole="partition_runtime_"+suffix;
    private final String observerRole="partition_observer_"+suffix;
    private final String rolePassword=UUID.randomUUID().toString();
    private JdbcTemplate admin;
    private JdbcTemplate migration;
    private JdbcTemplate runtime;
    private JdbcTemplate observer;
    private DriverManagerDataSource runtimeSource;
    private MetricReceiptRepository receipts;
    private LocalDate today;

    /**
     * 创建本例唯一角色与 schema，只有迁移身份拥有表，运行角色仅持 DML 与两个显式维护入口。
     * @throws Exception 正式迁移、授权或真实 MyBatis 会话初始化失败
     */
    @BeforeEach void prepareRolesAndSchema() throws Exception {
        String url=System.getenv("LISOPS_METRIC_PARTITION_TEST_JDBC_URL");
        admin=MybatisPersistenceTestSupport.jdbc(new DriverManagerDataSource(url,
                System.getenv("LISOPS_METRIC_PARTITION_TEST_ADMIN_USER"),
                System.getenv("LISOPS_METRIC_PARTITION_TEST_ADMIN_PASSWORD")));
        for (String role: new String[]{migrationRole,runtimeRole,observerRole}) {
            admin.execute("CREATE ROLE "+role+" LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION PASSWORD '"+rolePassword+"'");
        }
        admin.execute("CREATE SCHEMA "+schema+" AUTHORIZATION "+migrationRole);
        admin.execute("GRANT USAGE ON SCHEMA "+schema+" TO "+runtimeRole+","+observerRole);
        admin.execute("ALTER DEFAULT PRIVILEGES FOR ROLE "+migrationRole+" IN SCHEMA "+schema
                +" GRANT SELECT,INSERT,UPDATE,DELETE ON TABLES TO "+runtimeRole+","+observerRole);
        // 模拟部署环境存在额外默认函数授权，V7 必须将其从高权限维护入口撤销。
        admin.execute("ALTER DEFAULT PRIVILEGES FOR ROLE "+migrationRole+" IN SCHEMA "+schema
                +" GRANT EXECUTE ON FUNCTIONS TO "+observerRole);
        String scopedUrl=url+(url.contains("?") ? "&" : "?")+"currentSchema="+schema;
        var migrationSource=new DriverManagerDataSource(scopedUrl,migrationRole,rolePassword);
        new SchemaMigrator(new RuntimeProperties.Database(true,true,url,runtimeRole,rolePassword,migrationRole,rolePassword,
                schema,4,Duration.ofSeconds(2),Duration.ofSeconds(2))).migrate(migrationSource);
        migration=MybatisPersistenceTestSupport.jdbc(migrationSource);
        runtimeSource=new DriverManagerDataSource(scopedUrl,runtimeRole,rolePassword);
        runtime=MybatisPersistenceTestSupport.jdbc(runtimeSource);
        observer=MybatisPersistenceTestSupport.jdbc(new DriverManagerDataSource(scopedUrl,observerRole,rolePassword));
        var sql=MybatisPersistenceTestSupport.sqlSession(runtimeSource,MetricReceiptMapper.class);
        receipts=new MetricReceiptRepository(sql.getMapper(MetricReceiptMapper.class),new TransactionTemplate(new DataSourceTransactionManager(runtimeSource)),
                mock(MetricDimensionRegistry.class),mock(MetricIdentityGuard.class));
        today=migration.queryForObject("SELECT (clock_timestamp() AT TIME ZONE 'UTC')::date",Date.class).toLocalDate();
    }

    /** 仅释放本例唯一 schema 和角色，不删除外部服务或共享数据。 */
    @AfterEach void removeRolesAndSchema() {
        if (admin==null) return;
        admin.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");
        for (String role: new String[]{observerRole,runtimeRole,migrationRole}) admin.execute("DROP ROLE IF EXISTS "+role);
    }

    /** 原始 DROP 仍拒绝，而正式仓库清理路径能删除迁移角色拥有的八天前空分区。 */
    @Test void runtimeCleansOldEmptyPartitionWithoutOwningAnyTable() {
        String expired=partition(today.minusDays(8));
        assertSqlState("42501",()->runtime.execute("DROP TABLE "+expired));
        assertThat(runtime.queryForObject("SELECT pg_get_userbyid(relowner)<>current_user FROM pg_class WHERE oid=?::regclass",
                Boolean.class,expired)).isTrue();
        assertThat(runtime.queryForObject("SELECT has_schema_privilege(current_user,?,'CREATE')",Boolean.class,schema)).isFalse();
        assertThat(runtime.queryForObject("SELECT rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication FROM pg_roles WHERE rolname=current_user",Boolean.class)).isFalse();
        receipts.cleanupAuxiliary();
        assertThat(exists(expired)).isFalse();
        assertThat(exists(partition(today))).isTrue();
    }

    /** 分区缺失后运行角色可恢复当日合法分区，任意旧日、未来日和 NULL 均拒绝。 */
    @Test void runtimeCreatesOnlyBoundedReceivingDaysWithMigrationOwnership() {
        migration.execute("DROP TABLE "+partition(today));
        runtime.queryForObject("SELECT ensure_metric_receipt_partition(?)",Object.class,Date.valueOf(today));
        runtime.queryForObject("SELECT ensure_metric_receipt_partition(?)",Object.class,Date.valueOf(today));
        assertThat(runtime.queryForObject("SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid=?::regclass",
                String.class,partition(today))).isEqualTo(migrationRole);
        assertSqlState("22023",()->runtime.execute("SELECT ensure_metric_receipt_partition(NULL)"));
        assertSqlState("22023",()->runtime.queryForObject("SELECT ensure_metric_receipt_partition(?)",Object.class,Date.valueOf(today.minusDays(2))));
        assertSqlState("22023",()->runtime.queryForObject("SELECT ensure_metric_receipt_partition(?)",Object.class,Date.valueOf(today.plusDays(1))));
        assertSqlState("42501",()->runtime.execute("CREATE TABLE forbidden_partition_object(id integer)"));
    }

    /**
     * 即使旁观角色拥有同等 DML 且有默认函数授权，也不能调用迁移角色的维护权限。
     * @throws SQLException 临时对象夹具或数据库连接操作失败
     */
    @Test void maintenanceExecutionIsExplicitAndIgnoresTemporaryShadowObjects() throws SQLException {
        assertSqlState("42501",()->observer.execute("SELECT drop_expired_metric_receipt_partitions()"));
        assertSqlState("42501",()->observer.execute("SELECT ensure_metric_receipt_partition(CURRENT_DATE)"));
        try (Connection connection=runtimeSource.getConnection(); var statements=connection.createStatement()) {
            statements.execute("CREATE TEMP TABLE metric_receipts(first_received_at timestamptz)");
            statements.execute("SET search_path TO pg_temp,public");
            statements.execute("SELECT "+schema+".drop_expired_metric_receipt_partitions()");
            try (var shadow=statements.executeQuery("SELECT to_regclass('pg_temp.metric_receipts') IS NOT NULL")) {
                shadow.next(); assertThat(shadow.getBoolean(1)).isTrue();
            }
        }
        assertThat(exists(partition(today.minusDays(8)))).isFalse();
    }

    /** 名称伪装成旧日期但实际覆盖未来的分区，不能通过清理入口删除。 */
    @Test void cleanupRechecksPartitionBoundsInsteadOfTrustingItsName() {
        String misleading=partition(today.minusDays(20));
        migration.execute("CREATE TABLE "+misleading+" PARTITION OF metric_receipts FOR VALUES FROM ('"
                +today.plusDays(5)+" 00:00:00+00') TO ('"+today.plusDays(6)+" 00:00:00+00')");
        receipts.cleanupAuxiliary();
        assertThat(exists(misleading)).isTrue();
        assertThat(exists(partition(today))).isTrue();
    }

    /**
     * 并发持有目标分区写锁时清理应明确超时，释放后重试才可删除。
     * @throws SQLException 并发写锁夹具或数据库连接操作失败
     */
    @Test void cleanupNeverDropsAPartitionWhileAWriterHoldsItsLock() throws SQLException {
        String expired=partition(today.minusDays(8));
        try (Connection writer=runtimeSource.getConnection(); var statements=writer.createStatement()) {
            writer.setAutoCommit(false);
            statements.execute("LOCK TABLE "+expired+" IN ROW EXCLUSIVE MODE");
            assertSqlState("55P03",()->receipts.cleanupAuxiliary());
            assertThat(exists(expired)).isTrue();
            writer.rollback();
        }
        receipts.cleanupAuxiliary();
        assertThat(exists(expired)).isFalse();
    }

    /**
     * 仅将测试生成的数据库 UTC 日期转换为白名单分区名。
     * @param day 明确的测试日期
     * @return 正式分区命名格式
     */
    private static String partition(LocalDate day) { return "metric_receipts_"+day.format(DateTimeFormatter.BASIC_ISO_DATE); }

    /**
     * 查询当前测试 schema 内的表是否仍存在。
     * @param relation 固定测试分区名
     * @return 表存在时为 true
     */
    private boolean exists(String relation) { return Boolean.TRUE.equals(migration.queryForObject("SELECT to_regclass(?) IS NOT NULL",Boolean.class,relation)); }

    /**
     * 校验数据库明确拒绝的 SQLSTATE，避免宽泛异常掩盖其他故障。
     * @param expected 预期 PostgreSQL 错误码
     * @param operation 被验证的真实数据库操作
     */
    private static void assertSqlState(String expected,Runnable operation) {
        assertThatThrownBy(operation::run).isInstanceOf(DataAccessException.class).satisfies(failure->{
            Throwable cause=((DataAccessException)failure).getMostSpecificCause();
            assertThat(cause).isInstanceOf(SQLException.class);
            assertThat(((SQLException)cause).getSQLState()).isEqualTo(expected);
        });
    }
}
