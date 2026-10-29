package io.lisops.foundation.http;

import com.fasterxml.jackson.databind.Module;
import io.lisops.contracts.EntityId;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.format.FormatterRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 使用 Spring MVC 与 Jackson 官方扩展点统一实体 ID 的严格字符串边界。 */
@Configuration(proxyBeanMethods = false)
public class EntityIdWebConfiguration implements WebMvcConfigurer {
    /**
     * 注册只影响 EntityId 的 JSON 模块，计数、版本与时间字段维持数值语义。
     *
     * @return 自动注册到 Spring 管理 ObjectMapper 的实体身份模块
     */
    @Bean
    public Module entityIdJsonModule() { return new EntityIdJsonModule(); }

    /**
     * 为路径和查询参数提供同一严格解析规则，拒绝前导零、UUID 与超出 bigint 的值。
     *
     * @param registry Spring MVC 参数转换器注册表
     */
    @Override
    public void addFormatters(FormatterRegistry registry) {
        registry.addConverter(String.class, EntityId.class, EntityId::parse);
    }
}
