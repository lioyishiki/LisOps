package io.lisops.foundation.persistence;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.persistence.id.EntityIdentityConfiguration;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/** 装配独立迁移及运行数据库账号、连接池、事务和 MyBatis 分页乐观锁组件。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "lisops.database", name = "enabled", havingValue = "true")
@MapperScan(basePackageClasses = FoundationRecordMapper.class)
@EnableTransactionManagement
@Import(EntityIdentityConfiguration.class)
public class PersistenceConfiguration {
    /**
     * 在运行数据源启用前按配置执行迁移，迁移连接使用独立高权限账号且及时关闭。
     *
     * @param properties 当前服务角色、实例和运行边界配置
     * @return 本次执行迁移数的状态；未启用迁移时数量为零
     * @throws SQLException 数据库连接、迁移或咨询锁操作失败
     */
    @Bean
    public SchemaState schemaState(RuntimeProperties properties) throws SQLException {
        RuntimeProperties.Database database = properties.database();
        if (database.migrate()) {
            try (HikariDataSource migrations = migrationDataSource(database)) {
                return new SchemaState(new SchemaMigrator(database).migrate(migrations));
            }
        }
        return new SchemaState(0);
    }

    /**
     * 在迁移状态初始化后创建受限运行账号数据源，并绑定目标 schema。
     *
     * @param properties 当前服务角色、实例和运行边界配置
     * @return 使用受限运行账号并设置目标 schema 的 Hikari 数据源
     */
    @Bean(destroyMethod = "close")
    @DependsOn("schemaState")
    public HikariDataSource dataSource(RuntimeProperties properties) {
        RuntimeProperties.Database database = properties.database();
        HikariConfig pool = pool(database);
        pool.setUsername(database.username());
        pool.setPassword(database.password());
        pool.setSchema(database.schema());
        return new HikariDataSource(pool);
    }

    /**
     * 创建专用迁移连接池，限制池大小并设置数据库锁等待期限。
     *
     * @param database 数据库 schema、隔离账号和连接及迁移等待预算
     * @return 使用独立迁移账号并设锁等待期限的短期 Hikari 数据源
     */
    private static HikariDataSource migrationDataSource(RuntimeProperties.Database database) {
        HikariConfig pool = pool(database);
        pool.setMaximumPoolSize(3);
        pool.setUsername(database.migrationUsername());
        pool.setPassword(database.migrationPassword());
        pool.setConnectionInitSql("SET lock_timeout TO '" + database.migrationLockTimeout().toMillis() + "ms'");
        return new HikariDataSource(pool);
    }

    /**
     * 统一构造有界连接池参数，连接失败在实际使用时显式体现。
     *
     * @param database 数据库 schema、隔离账号和连接及迁移等待预算
     * @return 已设置连接数量及多层连接等待预算的连接池配置
     */
    private static HikariConfig pool(RuntimeProperties.Database database) {
        HikariConfig pool = new HikariConfig();
        pool.setJdbcUrl(database.url());
        pool.setMaximumPoolSize(database.maximumPoolSize());
        pool.setMinimumIdle(0);
        pool.setConnectionTimeout(database.connectionTimeout().toMillis());
        pool.setValidationTimeout(Math.min(1000, database.connectionTimeout().toMillis()));
        pool.setInitializationFailTimeout(-1);
        pool.addDataSourceProperty("connectTimeout", Math.max(1, database.connectionTimeout().toSeconds()));
        pool.addDataSourceProperty("socketTimeout", Math.max(1, database.connectionTimeout().toSeconds()));
        return pool;
    }

    /**
     * 基于运行数据源提供参数化 JDBC 访问组件。
     *
     * @param dataSource 仅使用受限运行账号的业务数据源
     * @return 绑定受限运行数据源的参数化 JDBC 组件
     */
    @Bean public JdbcTemplate jdbcTemplate(DataSource dataSource) { return new JdbcTemplate(dataSource); }
    /**
     * 使用同一数据源提供 Spring 数据库事务边界。
     *
     * @param dataSource 仅使用受限运行账号的业务数据源
     * @return 与业务 JDBC 访问共享同一数据源的事务管理器
     */
    @Bean public PlatformTransactionManager transactionManager(DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    /**
     * 启用乐观锁和 PostgreSQL 分页，限制单页最多一百条。
     *
     * @return 包含乐观锁及单页最多一百条分页策略的 MyBatis 拦截器
     */
    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptors = new MybatisPlusInterceptor();
        interceptors.addInnerInterceptor(new OptimisticLockerInnerInterceptor());
        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.POSTGRE_SQL);
        pagination.setMaxLimit(100L);
        interceptors.addInnerInterceptor(pagination);
        return interceptors;
    }

    /**
     * 创建版本查询仓库并立即验证元数据可读，尽早暴露迁移缺失。
     *
     * @param jdbcTemplate 以运行账号访问当前 schema 的 JDBC 组件
     * @return 已经成功读取当前元数据版本的只读版本仓库
     */
    @Bean
    public SchemaVersionRepository schemaVersionRepository(JdbcTemplate jdbcTemplate) {
        SchemaVersionRepository repository = new SchemaVersionRepository(jdbcTemplate);
        repository.currentVersion();
        return repository;
    }

    /**
     * 启动迁移执行数量的状态标记，用于约束运行数据源初始化顺序。
     *
     * @param migrationsExecuted 当前启动实际执行的迁移数量
     */
    public record SchemaState(int migrationsExecuted) {}
}
