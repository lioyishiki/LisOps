package io.lisops.apigateway.runtime;

import com.fasterxml.jackson.databind.Module;
import io.lisops.apigateway.security.GatewayBrowserBoundaryFilter;
import io.lisops.apigateway.security.GatewayManagementAccessFilter;
import io.lisops.foundation.http.EntityIdJsonModule;
import io.lisops.foundation.security.BrowserSecurityProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 显式装配官方响应式网关的项目边界，不加载 Servlet 会话运行体。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(BrowserSecurityProperties.class)
@Import({GatewayRuntimeController.class, GatewayFoundationTestController.class,
        GatewayObservabilityFilter.class, GatewayErrorWebExceptionHandler.class,
        GatewayBrowserBoundaryFilter.class, GatewayManagementAccessFilter.class})
public class ReactiveGatewayConfiguration {
    /** @return 沿用项目实体身份 JSON 字符串合同的官方 Jackson 扩展 */
    @Bean
    public Module entityIdJsonModule() { return new EntityIdJsonModule(); }
}
