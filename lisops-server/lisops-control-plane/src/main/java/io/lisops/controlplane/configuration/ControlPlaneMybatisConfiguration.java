package io.lisops.controlplane.configuration;

import com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer;
import io.lisops.contracts.EntityId;
import io.lisops.foundation.persistence.id.EntityIdTypeHandler;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.type.ObjectTypeHandler;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 注册实体 BIGINT 与随机 UUID 的独立映射，共享平台数据源和事务。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "lisops.database", name = "enabled", havingValue = "true")
@MapperScan(basePackages = "io.lisops.controlplane", annotationClass = Mapper.class)
public class ControlPlaneMybatisConfiguration {
    /**
     * 实体身份绑定 BIGINT，随机 UUID 保留原生绑定；权威查询每次直接读取数据库。
     *
     * @return 注册独立类型处理器和语句级本地缓存的配置回调
     */
    @Bean
    public ConfigurationCustomizer uuidTypeHandler() {
        return configuration -> {
            configuration.getTypeHandlerRegistry().register(UUID.class, ObjectTypeHandler.class);
            configuration.getTypeHandlerRegistry().register(EntityId.class, EntityIdTypeHandler.class);
            // 权限、行锁和数据库时间都参与实时裁决，不能复用同事务内先前查询结果。
            configuration.setLocalCacheScope(LocalCacheScope.STATEMENT);
        };
    }
}
