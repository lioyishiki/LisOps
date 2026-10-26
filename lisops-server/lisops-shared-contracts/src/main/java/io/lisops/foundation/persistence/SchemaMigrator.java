package io.lisops.foundation.persistence;

import io.lisops.foundation.config.RuntimeProperties;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;

/** 在 schema 级 PostgreSQL 咨询锁下执行 Flyway 迁移，限制并发迁移和等待预算。 */
public final class SchemaMigrator {
    private final RuntimeProperties.Database database;

    /** 绑定已校验的数据库 schema 和迁移锁预算。 */
    public SchemaMigrator(RuntimeProperties.Database database) { this.database = database; }

    /** 持有专用连接锁执行迁移，成功或异常都释放咨询锁。 */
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

    /** 创建禁止 clean、自动基线且要求校验一致的 Flyway 实例。 */
    public Flyway flyway(DataSource migrationDataSource) {
        return Flyway.configure().dataSource(migrationDataSource).schemas(database.schema())
                .defaultSchema(database.schema()).locations("classpath:db/migration")
                .cleanDisabled(true).baselineOnMigrate(false).validateOnMigrate(true)
                .lockRetryCount(0).load();
    }

    /** 轮询尝试获取 schema 对应咨询锁，超过预算明确报锁等待失败。 */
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

    /** 在获取锁的同一连接上释放咨询锁。 */
    private void releaseLock(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
            statement.setLong(1, lockKey());
            statement.execute();
        }
    }

    /** 以项目固定前缀与 schema 哈希生成迁移互斥键。 */
    public long lockKey() { return 0x4c49534f00000000L | Integer.toUnsignedLong(database.schema().hashCode()); }

    /** 短暂让出执行线程控制轮询频率，中断时恢复标志并转换为 SQL 中断错误。 */
    private static void pause() throws SQLException {
        try {
            Thread.sleep(Duration.ofMillis(50));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SQLException("Migration lock wait interrupted", "57014");
        }
    }
}
