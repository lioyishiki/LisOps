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

class DatabaseFoundationIntegrationTest {
    private RuntimeProperties.Database database;
    private String schema;
    @TempDir Path migrationDirectory;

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

    @AfterEach void removeSchema() throws SQLException {
        if (database == null) return;
        try (Connection connection = migrationConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test void emptyMigrationIsRepeatableAndRuntimeCannotPerformDdl() throws SQLException {
        try (HikariDataSource migrations = migrations()) {
            SchemaMigrator migrator = new SchemaMigrator(database);
            assertThat(migrator.migrate(migrations)).isEqualTo(3);
            assertThat(migrator.migrate(migrations)).isZero();
        }
        try (Connection runtime = runtimeConnection(); var statement = runtime.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            try (var rows = statement.executeQuery("SELECT count(*) FROM flyway_schema_history WHERE success")) {
                rows.next(); assertThat(rows.getInt(1)).isEqualTo(3);
            }
            assertThatThrownBy(() -> statement.execute("CREATE TABLE forbidden (id integer)"))
                    .isInstanceOf(SQLException.class).extracting(failure -> ((SQLException) failure).getSQLState()).isEqualTo("42501");
            assertThatThrownBy(() -> statement.execute("ALTER TABLE foundation_records ADD COLUMN forbidden integer"))
                    .isInstanceOf(SQLException.class).extracting(failure -> ((SQLException) failure).getSQLState()).isEqualTo("42501");
        }
    }

    @Test void concurrentMigrationsCreateOnlyOneHistoryRow() throws Exception {
        try (HikariDataSource migrations = migrations(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> new SchemaMigrator(database).migrate(migrations));
            var second = executor.submit(() -> new SchemaMigrator(database).migrate(migrations));
            assertThat(first.get(15, TimeUnit.SECONDS) + second.get(15, TimeUnit.SECONDS)).isEqualTo(3);
            JdbcTemplate jdbc = new JdbcTemplate(migrations);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".flyway_schema_history WHERE success", Integer.class)).isEqualTo(3);
        }
    }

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
                    FoundationRecord original = service.page(new FoundationRecordService.PageRequest(1, 1, "id")).records().getFirst();
                    service.update(new FoundationRecordService.UpdateRequest(original.getId(), "first-wins", original.getVersion()));
                    assertThatThrownBy(() -> service.update(new FoundationRecordService.UpdateRequest(original.getId(), "stale", original.getVersion())))
                            .isInstanceOf(ApiException.class);
                    FoundationRecord updated = service.page(new FoundationRecordService.PageRequest(1, 1, "id")).records().getFirst();
                    assertThat(updated.getLabel()).isEqualTo("first-wins");
                    assertThat(updated.getVersion()).isEqualTo(original.getVersion() + 1);
                    assertThat(context.getBean(SchemaVersionRepository.class).currentVersion()).isEqualTo("3");
                });
    }

    private HikariDataSource migrations() {
        HikariConfig pool = new HikariConfig();
        pool.setJdbcUrl(database.url()); pool.setUsername(database.migrationUsername());
        pool.setPassword(database.migrationPassword()); pool.setMaximumPoolSize(6);
        pool.setMinimumIdle(0); pool.setConnectionTimeout(2000); pool.setInitializationFailTimeout(-1);
        return new HikariDataSource(pool);
    }

    private Connection migrationConnection() throws SQLException {
        return DriverManager.getConnection(database.url(), database.migrationUsername(), database.migrationPassword());
    }

    private Connection runtimeConnection() throws SQLException {
        return DriverManager.getConnection(database.url(), database.username(), database.password());
    }

    private static String identifier(String identifier) { return "\"" + identifier.replace("\"", "\"\"") + "\""; }

    private static String required(String name) {
        String configured = System.getenv(name);
        if (configured == null || configured.isBlank()) throw new IllegalStateException("Required integration environment: " + name);
        return configured;
    }
}
