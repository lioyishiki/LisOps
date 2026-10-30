package io.lisops.controlplane.support;

import io.lisops.foundation.http.EntityIdJsonModule;
import io.lisops.foundation.http.EntityIdWebConfiguration;
import java.util.List;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 独立 MVC 测试复用正式转换器和 JSON 模块，不依赖 Boot 的模块自动装配。 */
@Configuration(proxyBeanMethods = false)
@Import(EntityIdWebConfiguration.class)
public class EntityIdWebTestConfiguration implements WebMvcConfigurer {
    /**
     * 将正式身份模块安装到测试实际使用的 MVC JSON 转换器。
     * @param converters Spring 已创建的标准 HTTP 消息转换器
     */
    @Override public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
        for (HttpMessageConverter<?> converter : converters) {
            if (converter instanceof MappingJackson2HttpMessageConverter jackson) {
                jackson.getObjectMapper().registerModule(new EntityIdJsonModule());
            }
        }
    }
}
