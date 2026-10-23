package io.lisops.foundation.persistence;

import io.lisops.foundation.config.RuntimeProperties;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;

public final class SchemaMigrator {
    private final RuntimeProperties.Database database;

    public SchemaMigrator(RuntimeProperties.Database database) { this.database = database; }

    public int migrate(DataSource migrationDataSource) throws SQLException {
        try (Connection lockConnection = migrationDataSource.getConnection()) {
            acquireLock(lockConnection);
            try {
                return flyway(migrationDataSource).migrate().migrationsExecuted;
            } finally {
                releaseLock(lockConnection);
            }
        }
    }

    public Flyway flyway(DataSource migrationDataSource) {
        return Flyway.configure().dataSource(migrationDataSource).schemas(database.schema())
                .defaultSchema(database.schema()).locations("classpath:db/migration")
                .cleanDisabled(true).baselineOnMigrate(false).validateOnMigrate(true)
                .lockRetryCount(0).load();
    }

    private void acquireLock(Connection connection) throws SQLException {
        long deadline = System.nanoTime() + database.migrationLockTimeout().toNanos();
        try (PreparedStatement statement = connection.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
            statement.setLong(1, lockKey());
            do {
                try (ResultSet acquired = statement.executeQuery()) {
                    acquired.next();
                    if (acquired.getBoolean(1)) return;
                }
                pause();
            } while (System.nanoTime() < deadline);
        }
        throw new SQLException("Migration lock wait exceeded configured timeout", "55P03");
    }

    private void releaseLock(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
            statement.setLong(1, lockKey());
            statement.execute();
        }
    }

    public long lockKey() { return 0x4c49534f00000000L | Integer.toUnsignedLong(database.schema().hashCode()); }

    private static void pause() throws SQLException {
        try {
            Thread.sleep(Duration.ofMillis(50));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SQLException("Migration lock wait interrupted", "57014");
        }
    }
}
