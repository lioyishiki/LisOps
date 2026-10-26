package io.lisops.controlplane.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RecoveryEpochIntegrationTest {
    private String schema;
    @BeforeEach void prepare() throws Exception {
        schema="p04_recovery_"+UUID.randomUUID().toString().replace("-","");
        try (var connection=connect();var statement=connection.createStatement()) { statement.execute("CREATE SCHEMA "+schema); }
        Flyway.configure().dataSource(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),required("LISOPS_TEST_DB_MIGRATION_PASSWORD"))
                .schemas(schema).defaultSchema(schema).load().migrate();
    }
    @AfterEach void cleanup() throws Exception {
        if (schema!=null) try (var connection=connect();var statement=connection.createStatement()) { statement.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE"); }
    }
    @Test void trustedHighWaterRepairIsTransactionalAndCannotOpenBusinessByItself() throws Exception {
        var manifest=RecoverySigning.JSON.createObjectNode().put("manifestId",UUID.randomUUID().toString()).put("epochHighWaterH",100);
        try (var connection=transaction()) {
            try (var statement=connection.createStatement()) { statement.execute("UPDATE agent_epoch_allocator SET high_water=7"); }
            connection.commit();
            assertThatThrownBy(()->RecoveryDatabase.requireEpochFloor(connection,manifest)).isInstanceOf(IllegalArgumentException.class);
            RecoveryDatabase.repairEpochFloor(connection,manifest);
            assertThat(highWater(connection)).isEqualTo(101);
            assertThat(audits(connection)).isEqualTo(1);
            connection.rollback();
            assertThat(highWater(connection)).isEqualTo(7);
            assertThat(audits(connection)).isZero();
            RecoveryDatabase.repairEpochFloor(connection,manifest);connection.commit();
        }
        try (var connection=transaction()) {
            RecoveryDatabase.requireEpochFloor(connection,manifest);
            assertThat(highWater(connection)).isEqualTo(101);
            assertThatThrownBy(()->RecoveryDatabase.requireReproved(connection,manifest)).isInstanceOf(IllegalArgumentException.class);
        }
    }
    private Connection transaction() throws Exception { var connection=connect();connection.setSchema(schema);connection.setAutoCommit(false);return connection; }
    private long highWater(Connection connection) throws Exception {
        try (var statement=connection.createStatement();var row=statement.executeQuery("SELECT high_water FROM agent_epoch_allocator")) { row.next();return row.getLong(1); }
    }
    private long audits(Connection connection) throws Exception {
        try (var statement=connection.createStatement();var row=statement.executeQuery("SELECT count(*) FROM audit_events")) { row.next();return row.getLong(1); }
    }
    private Connection connect() throws Exception { return DriverManager.getConnection(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),required("LISOPS_TEST_DB_MIGRATION_PASSWORD")); }
    private static String required(String name) { String configured=System.getenv(name);if (configured==null || configured.isBlank()) throw new IllegalStateException("Missing test environment: "+name);return configured; }
}
