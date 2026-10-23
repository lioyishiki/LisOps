package io.lisops.foundation.persistence;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.lisops.foundation.config.RuntimeProperties;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "lisops.database", name = "enabled", havingValue = "true")
@MapperScan(basePackageClasses = FoundationRecordMapper.class)
@EnableTransactionManagement
public class PersistenceConfiguration {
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

    private static HikariDataSource migrationDataSource(RuntimeProperties.Database database) {
        HikariConfig pool = pool(database);
        pool.setMaximumPoolSize(3);
        pool.setUsername(database.migrationUsername());
        pool.setPassword(database.migrationPassword());
        pool.setConnectionInitSql("SET lock_timeout TO '" + database.migrationLockTimeout().toMillis() + "ms'");
        return new HikariDataSource(pool);
    }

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

    @Bean public JdbcTemplate jdbcTemplate(DataSource dataSource) { return new JdbcTemplate(dataSource); }
    @Bean public PlatformTransactionManager transactionManager(DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptors = new MybatisPlusInterceptor();
        interceptors.addInnerInterceptor(new OptimisticLockerInnerInterceptor());
        PaginationInnerInterceptor pagination = new PaginationInnerInterceptor(DbType.POSTGRE_SQL);
        pagination.setMaxLimit(100L);
        interceptors.addInnerInterceptor(pagination);
        return interceptors;
    }

    @Bean
    public SchemaVersionRepository schemaVersionRepository(JdbcTemplate jdbcTemplate) {
        SchemaVersionRepository repository = new SchemaVersionRepository(jdbcTemplate);
        repository.currentVersion();
        return repository;
    }

    public record SchemaState(int migrationsExecuted) {}
}
