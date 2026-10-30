package io.lisops.foundation.configuration;

import io.lisops.foundation.health.DependencyProbe;
import io.lisops.foundation.persistence.FoundationPersistenceTestController;
import io.lisops.foundation.persistence.FoundationRecordService;
import io.lisops.foundation.persistence.PersistenceConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** 装配数据库迁移、事务、MyBatis 与持久化基础入口。 */
@Configuration(proxyBeanMethods = false)
@Import({
        PersistenceConfiguration.class,
        FoundationRecordService.class,
        FoundationPersistenceTestController.class
})
public class DatabaseConfiguration {
    /**
     * 仅在数据库启用时执行轻量 SQL 检查连接。
     *
     * @param database 访问当前 schema 的参数化运行账号 JDBC 组件
     * @return 执行轻量 SELECT 1 的数据库可用性探测
     */
    @Bean
    @ConditionalOnProperty(name = "lisops.database.enabled", havingValue = "true")
    DependencyProbe databaseProbe(JdbcTemplate database) {
        return new DependencyProbe("database", () -> database.queryForObject("SELECT 1", Integer.class) == 1);
    }
}
