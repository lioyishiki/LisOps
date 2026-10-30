package io.lisops.foundation.persistence.id;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer;
import com.baomidou.mybatisplus.autoconfigure.MybatisPlusPropertiesCustomizer;
import com.baomidou.mybatisplus.core.incrementer.IdentifierGenerator;
import io.lisops.contracts.EntityId;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 统一实体 ID 的官方租约发号和 MyBatis 映射，关闭未经协调的默认 worker 发号。 */
@Configuration(proxyBeanMethods = false)
public class EntityIdentityConfiguration {
    /**
     * 为当前写入进程申请独占节点；数据源在 Flyway 成功后才可用。
     *
     * @param dataSource 已绑定业务 schema 的受限运行账号数据源
     * @return 随 Spring 容器关闭而归还节点的官方 CosId 组合
     */
    @Bean(destroyMethod = "close")
    public SnowflakeIds snowflakeIds(DataSource dataSource) { return new SnowflakeIds(dataSource); }

    /**
     * 让所有实体身份使用 BIGINT 参数绑定，不依赖 JDBC 字符串强转。
     *
     * @return 向官方配置注册唯一 EntityId 类型处理器的回调
     */
    @Bean
    public ConfigurationCustomizer entityIdTypeHandler() {
        return configuration -> configuration.getTypeHandlerRegistry().register(EntityId.class, EntityIdTypeHandler.class);
    }

    /**
     * 默认要求用例显式赋值实体主键，避免 MyBatis-Plus 静默使用本机默认节点。
     *
     * @return 将默认主键策略设为 INPUT 的官方属性回调
     */
    @Bean
    public MybatisPlusPropertiesCustomizer explicitEntityIds() {
        return properties -> properties.getGlobalConfig().getDbConfig().setIdType(IdType.INPUT);
    }

    /**
     * 对明确选择 ASSIGN_ID 的数值或字符串字段也复用相同的分布式发号器。
     *
     * @param ids 已取得数据库独占租约的唯一发号组件
     * @return 不会自行选择 worker 的 MyBatis-Plus 官方发号扩展
     */
    @Bean
    public IdentifierGenerator entityIdentifierGenerator(SnowflakeIds ids) {
        return entity -> ids.generate();
    }
}
