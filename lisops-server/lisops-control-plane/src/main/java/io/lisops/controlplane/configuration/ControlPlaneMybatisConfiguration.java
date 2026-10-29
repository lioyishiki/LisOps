package io.lisops.controlplane.configuration;

import com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.type.ObjectTypeHandler;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 注册控制面业务 Mapper 及 PostgreSQL 原生 UUID 映射，共享平台数据源和事务。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "lisops.database", name = "enabled", havingValue = "true")
@MapperScan(basePackages = "io.lisops.controlplane", annotationClass = Mapper.class)
public class ControlPlaneMybatisConfiguration {
    /**
     * 让框架生成的 UUID 参数同样复用 PostgreSQL 原生对象绑定。
     *
     * @return 将 UUID 注册到框架已有 ObjectTypeHandler 的配置回调
     */
    @Bean
    public ConfigurationCustomizer uuidTypeHandler() {
        return configuration -> configuration.getTypeHandlerRegistry().register(UUID.class, ObjectTypeHandler.class);
    }
}
