package io.lisops.foundation.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import org.flywaydb.core.Flyway;
import org.springframework.core.io.ClassPathResource;
import org.junit.jupiter.api.io.TempDir;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.api.exception.FlywayValidateException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

/** 使用真实 PostgreSQL 验证迁移并发与权限、校验漂移、分页、事务及乐观锁。 */
class DatabaseFoundationIntegrationTest {
    private RuntimeProperties.Database database;
    private String schema;
    @TempDir Path migrationDirectory;

    /**
     * 为每例创建唯一 schema 并仅授予运行账号必要表和序列权限。
     *
     * @throws SQLException 数据库连接、迁移或咨询锁操作失败
     */
    @BeforeEach void prepareSchema() throws SQLException {
        schema = "test_" + UUID.randomUUID().toString().replace("-", "");
        database = new RuntimeProperties.Database(true, true, required("LISOPS_TEST_DB_URL"),
                required("LISOPS_TEST_DB_USERNAME"), required("LISOPS_TEST_DB_PASSWORD"),
                required("LISOPS_TEST_DB_MIGRATION_USERNAME"), required("LISOPS_TEST_DB_MIGRATION_PASSWORD"),
                schema, 4, Duration.ofSeconds(2), Duration.ofSeconds(2));
        try (Connection connection = migrationConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            statement.execute("GRANT USAGE ON SCHEMA " + schema + " TO " + identifier(database.username()));
            statement.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA " + schema
                    + " GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO " + identifier(database.username()));
            statement.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA " + schema
                    + " GRANT USAGE, SELECT ON SEQUENCES TO " + identifier(database.username()));
        }
    }

    /**
     * 仅删除本例唯一 schema，释放真实数据库夹具。
     *
     * @throws SQLException 数据库连接、迁移或咨询锁操作失败
     */
    @AfterEach void removeSchema() throws SQLException {
        if (database == null) return;
        try (Connection connection = migrationConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    /**
     * 验证首次迁移、重复无操作及运行账号禁止建表改表。
     *
     * @throws SQLException 数据库连接、迁移或咨询锁操作失败
     */
    @Test void emptyMigrationIsRepeatableAndRuntimeCannotPerformDdl() throws SQLException {
        try (HikariDataSource migrations = migrations()) {
            SchemaMigrator migrator = new SchemaMigrator(database);
            int availableMigrations=migrator.flyway(migrations).info().all().length;
            assertThat(migrator.migrate(migrations)).isEqualTo(availableMigrations);
            assertThat(migrator.migrate(migrations)).isZero();
            assertThat(new JdbcTemplate(migrations).queryForObject("SELECT count(*) FROM " + schema
                    + ".flyway_schema_history WHERE success",Integer.class)).isEqualTo(availableMigrations);
        }
        try (Connection runtime = runtimeConnection(); var statement = runtime.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            try (var rows = statement.executeQuery("SELECT has_function_privilege(current_user,"
                    + "'ensure_metric_receipt_partition(date)','EXECUTE'),has_function_privilege(current_user,"
                    + "'drop_expired_metric_receipt_partitions()','EXECUTE'),"
                    + "pg_get_userbyid(relowner)<>current_user FROM pg_class WHERE oid='metric_receipts'::regclass")) {
                rows.next(); assertThat(rows.getBoolean(1)).isTrue(); assertThat(rows.getBoolean(2)).isTrue();
                assertThat(rows.getBoolean(3)).isTrue();
            }
            statement.execute("SELECT ensure_metric_receipt_partition((clock_timestamp() AT TIME ZONE 'UTC')::date)");
            statement.execute("SELECT drop_expired_metric_receipt_partitions()");
            assertThatThrownBy(() -> statement.execute("CREATE TABLE forbidden (id integer)"))
                    .isInstanceOf(SQLException.class).extracting(failure -> ((SQLException) failure).getSQLState()).isEqualTo("42501");
            assertThatThrownBy(() -> statement.execute("ALTER TABLE foundation_records ADD COLUMN forbidden integer"))
                    .isInstanceOf(SQLException.class).extracting(failure -> ((SQLException) failure).getSQLState()).isEqualTo("42501");
        }
    }

    /**
     * 验证并发启动只执行每条迁移一次，历史记录无重复。
     *
     * @throws Exception 临时迁移文件读写或并发迁移等待失败
     */
    @Test void concurrentMigrationsCreateOnlyOneHistoryRow() throws Exception {
        // 此正向用例需要覆盖完整 schema 的 DDL 时间；锁耗尽负例仍使用默认两秒预算。
        database = new RuntimeProperties.Database(database.enabled(), database.migrate(), database.url(),
                database.username(), database.password(), database.migrationUsername(), database.migrationPassword(),
                database.schema(), database.maximumPoolSize(), database.connectionTimeout(), Duration.ofSeconds(10));
        try (HikariDataSource migrations = migrations(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            int availableMigrations=new SchemaMigrator(database).flyway(migrations).info().all().length;
            var first = executor.submit(() -> new SchemaMigrator(database).migrate(migrations));
            var second = executor.submit(() -> new SchemaMigrator(database).migrate(migrations));
            assertThat(first.get(15, TimeUnit.SECONDS) + second.get(15, TimeUnit.SECONDS)).isEqualTo(availableMigrations);
            JdbcTemplate jdbc = new JdbcTemplate(migrations);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".flyway_schema_history WHERE success", Integer.class)).isEqualTo(availableMigrations);
        }
    }

    /**
     * 修改独立迁移副本以验证校验漂移被拒绝且已有数据保留。
     *
     * @throws Exception 临时迁移文件读写或并发迁移等待失败
     */
    @Test void checksumDriftIsRejectedWithoutDeletingExistingRows() throws Exception {
        Path migration = migrationDirectory.resolve("V1__foundation_schema.sql");
        Files.write(migration, new ClassPathResource("db/migration/V1__foundation_schema.sql").getContentAsByteArray());
        try (HikariDataSource migrations = migrations()) {
            Flyway flyway = Flyway.configure().configuration(new SchemaMigrator(database).flyway(migrations).getConfiguration())
                    .locations("filesystem:" + migrationDirectory).load();
            flyway.migrate();
            Files.writeString(migration, Files.readString(migration) + "\nCREATE TABLE forbidden_drift (id integer);\n");
            assertThatThrownBy(flyway::migrate).isInstanceOf(FlywayValidateException.class);
            JdbcTemplate jdbc = new JdbcTemplate(migrations);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".foundation_schema_metadata", Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT to_regclass(?) IS NULL", Boolean.class, schema + ".forbidden_drift")).isTrue();
        }
    }

    /**
     * 持有迁移咨询锁，验证竞争者在配置预算内明确失败。
     *
     * @throws SQLException 数据库连接、迁移或咨询锁操作失败
     */
    @Test void heldAdvisoryLockFailsWithinConfiguredBudget() throws SQLException {
        try (HikariDataSource migrations = migrations(); Connection held = migrations.getConnection();
             var statement = held.prepareStatement("SELECT pg_advisory_lock(?)")) {
            SchemaMigrator migrator = new SchemaMigrator(database);
            statement.setLong(1, migrator.lockKey()); statement.execute();
            long started = System.nanoTime();
            assertThatThrownBy(() -> migrator.migrate(migrations)).isInstanceOf(SQLException.class)
                    .hasMessageContaining("Migration lock wait");
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(Duration.ofMillis(1800), Duration.ofSeconds(4));
        }
    }

    /** 验证真实参数化分页、排序拒绝、成对写入回滚及旧版本更新冲突。 */
    @Test void parameterizedPagingTransactionAndOptimisticLockUseRealPostgres() {
        RuntimeProperties properties = new RuntimeProperties("control-plane", "db-test", "test",
                new RuntimeProperties.Http("http.invalid", 443), database,
                new RuntimeProperties.Ai(URI.create("https://ai.invalid:443"), Duration.ofMillis(500)));
        new ApplicationContextRunner().withUserConfiguration(PersistenceConfiguration.class,
                MybatisPlusAutoConfiguration.class, FoundationRecordService.class)
                .withBean(RuntimeProperties.class, () -> properties)
                .withPropertyValues("lisops.database.enabled=true").run(context -> {
                    assertThat(context).hasNotFailed();
                    FoundationRecordService service = context.getBean(FoundationRecordService.class);
                    for (int index = 0; index < 5; index++) service.insert("record-" + index);
                    assertThat(service.page(new FoundationRecordService.PageRequest(1, 2, "id")).records()).hasSize(2);
                    assertThat(service.page(new FoundationRecordService.PageRequest(3, 2, "id")).records()).hasSize(1);
                    assertThat(service.page(new FoundationRecordService.PageRequest(3, 2, "id")).total()).isEqualTo(5);
                    assertThatThrownBy(() -> service.page(new FoundationRecordService.PageRequest(1, 2, "id;DROP TABLE foundation_records")))
                            .isInstanceOf(ApiException.class);
                    assertThatThrownBy(() -> service.insertPair(new FoundationRecordService.PairRequest("rollback-a", null)))
                            .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
                    assertThat(service.page(new FoundationRecordService.PageRequest(1, 100, "id")).total()).isEqualTo(5);
                    var identities = service.page(new FoundationRecordService.PageRequest(1, 100, "id")).records().stream()
                            .map(record -> record.getId().value()).toList();
                    assertThat(identities).doesNotHaveDuplicates().isSorted();
                    assertThat(identities).allSatisfy(id -> {
                        assertThat(id).isGreaterThan(9007199254740991L);
                        assertThat((id >>> 12) & 1023).isLessThan(512);
                    });
                    FoundationRecord original = service.page(new FoundationRecordService.PageRequest(1, 1, "id")).records().getFirst();
                    service.update(new FoundationRecordService.UpdateRequest(original.getId(), "first-wins", original.getVersion()));
                    assertThatThrownBy(() -> service.update(new FoundationRecordService.UpdateRequest(original.getId(), "stale", original.getVersion())))
                            .isInstanceOf(ApiException.class);
                    FoundationRecord updated = service.page(new FoundationRecordService.PageRequest(1, 1, "id")).records().getFirst();
                    assertThat(updated.getLabel()).isEqualTo("first-wins");
                    assertThat(updated.getVersion()).isEqualTo(original.getVersion() + 1);
                    assertThat(context.getBean(SchemaVersionRepository.class).currentVersion()).isEqualTo("9");
                });
    }

    /**
     * 创建仅用于本例迁移账号的短期连接池。
     *
     * @return 使用当前独立测试 schema 迁移账号的短期 Hikari 连接池
     */
    private HikariDataSource migrations() {
        HikariConfig pool = new HikariConfig();
        pool.setJdbcUrl(database.url()); pool.setUsername(database.migrationUsername());
        pool.setPassword(database.migrationPassword()); pool.setMaximumPoolSize(6);
        pool.setMinimumIdle(0); pool.setConnectionTimeout(2000); pool.setInitializationFailTimeout(-1);
        return new HikariDataSource(pool);
    }

    /**
     * 以独立迁移身份建立数据库连接，供 schema 准备与清理。
     *
     * @return 以独立迁移账号建立的 JDBC 连接，调用方负责关闭
     * @throws SQLException 数据库连接、迁移或咨询锁操作失败
     */
    private Connection migrationConnection() throws SQLException {
        return DriverManager.getConnection(database.url(), database.migrationUsername(), database.migrationPassword());
    }

    /**
     * 以受限运行身份建立数据库连接，验证实际权限边界。
     *
     * @return 以受限运行账号建立的 JDBC 连接，调用方负责关闭
     * @throws SQLException 数据库连接、迁移或咨询锁操作失败
     */
    private Connection runtimeConnection() throws SQLException {
        return DriverManager.getConnection(database.url(), database.username(), database.password());
    }

    /**
     * 按 SQL 标识符规则双引号转义测试账号，避免拼接歧义。
     *
     * @param identifier 需要按 SQL 标识符规则转义的测试账号名
     * @return 采用双引号转义并包裹的 SQL 标识符文本
     */
    private static String identifier(String identifier) { return "\"" + identifier.replace("\"", "\"\"") + "\""; }

    /**
     * 读取必需数据库集成配置，缺失时失败且不输出秘密。
     *
     * @param name 需要读取且必须存在的外部集成测试环境变量名称
     * @return 指定集成环境变量的非空值，不会回显该值到错误消息
     * @throws IllegalStateException 真实数据库集成所需环境变量缺失或为空白
     */
    private static String required(String name) {
        String configured = System.getenv(name);
        if (configured == null || configured.isBlank()) throw new IllegalStateException("Required integration environment: " + name);
        return configured;
    }
}
