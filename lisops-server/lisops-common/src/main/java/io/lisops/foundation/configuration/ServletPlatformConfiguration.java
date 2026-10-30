package io.lisops.foundation.configuration;

import io.lisops.foundation.health.HealthController;
import io.lisops.foundation.health.ManagementAccessFilter;
import io.lisops.foundation.http.ApiExceptionHandler;
import io.lisops.foundation.http.EntityIdWebConfiguration;
import io.lisops.foundation.http.FoundationTestController;
import io.lisops.foundation.http.IdentityController;
import io.lisops.foundation.http.TraceFilter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 仅在 Servlet 运行角色装配 MVC 和线程请求上下文，避免响应式网关加载 Servlet 类型。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Import({HealthController.class, ManagementAccessFilter.class, ApiExceptionHandler.class,
        EntityIdWebConfiguration.class, FoundationTestController.class, IdentityController.class, TraceFilter.class})
public class ServletPlatformConfiguration {}
