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

    /**
     * 绑定已校验的数据库 schema 和迁移锁预算。
     *
     * @param database 数据库 schema、隔离账号和连接及迁移等待预算
     */
    public SchemaMigrator(RuntimeProperties.Database database) { this.database = database; }

    /**
     * 持有专用连接锁执行迁移，成功或异常都释放咨询锁。
     *
     * @param migrationDataSource 使用独立迁移账号的短期数据源
     * @return 本轮实际执行的迁移数量，数据库已是目标状态时为零
     * @throws SQLException 数据库连接、迁移或咨询锁操作失败
     */
    public int migrate(DataSource migrationDataSource) throws SQLException {
        try (Connection lockConnection = migrationDataSource.getConnection()) {
            acquireLock(lockConnection);
            try {
                int migrationsExecuted = flyway(migrationDataSource).migrate().migrationsExecuted;
                grantPartitionMaintenance(lockConnection);
                return migrationsExecuted;
            } finally {
                releaseLock(lockConnection);
            }
        }
    }

    /**
     * 创建禁止 clean、自动基线且要求校验一致的 Flyway 实例。
     *
     * @param migrationDataSource 使用独立迁移账号的短期数据源
     * @return 禁止清理和自动基线且启用迁移校验的 Flyway 实例
     */
    public Flyway flyway(DataSource migrationDataSource) {
        return Flyway.configure().dataSource(migrationDataSource).schemas(database.schema())
                .defaultSchema(database.schema()).locations("classpath:db/migration")
                .cleanDisabled(true).baselineOnMigrate(false).validateOnMigrate(true)
                .lockRetryCount(0).load();
    }

    /**
     * 只向配置的运行角色授予两个固定维护入口，不修改角色成员关系或表的所有权。
     *
     * @param connection 持有迁移互斥锁的迁移账号连接
     * @throws SQLException 维护函数缺失、角色不存在或授予权限失败
     */
    private void grantPartitionMaintenance(Connection connection) throws SQLException {
        // 标识符交由 PostgreSQL 的 %I 转义，配置中的角色或 schema 不能拼接成额外 SQL。
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT format('GRANT EXECUTE ON FUNCTION %I.ensure_metric_receipt_partition(date),
                    %I.drop_expired_metric_receipt_partitions() TO %I',?,?,?)
                """)) {
            statement.setString(1, database.schema());
            statement.setString(2, database.schema());
            statement.setString(3, database.username());
            try (ResultSet grant = statement.executeQuery(); var permissions = connection.createStatement()) {
                grant.next();
                permissions.execute(grant.getString(1));
            }
        }
    }

    /**
     * 轮询尝试获取 schema 对应咨询锁，超过预算明确报锁等待失败。
     *
     * @param connection 获取或释放咨询锁的同一数据库连接
     * @throws SQLException 咨询锁查询失败、等待超过配置预算或等待被中断
     */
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

    /**
     * 在获取锁的同一连接上释放咨询锁。
     *
     * @param connection 获取或释放咨询锁的同一数据库连接
     * @throws SQLException 数据库连接、迁移或咨询锁操作失败
     */
    private void releaseLock(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
            statement.setLong(1, lockKey());
            statement.execute();
        }
    }

    /**
     * 以项目固定前缀与 schema 哈希生成迁移互斥键。
     *
     * @return 由项目固定前缀和目标 schema 哈希组合的咨询锁键
     */
    public long lockKey() { return 0x4c49534f00000000L | Integer.toUnsignedLong(database.schema().hashCode()); }

    /**
     * 短暂让出执行线程控制轮询频率，中断时恢复标志并转换为 SQL 中断错误。
     *
     * @throws SQLException 轮询休眠被中断；方法会恢复当前线程的中断标志
     */
    private static void pause() throws SQLException {
        try {
            Thread.sleep(Duration.ofMillis(50));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SQLException("Migration lock wait interrupted", "57014");
        }
    }
}
