package io.lisops.foundation.configuration;

import io.lisops.foundation.config.RuntimeConfiguration;
import io.lisops.foundation.health.ReadinessState;
import io.lisops.foundation.http.RuntimeIdentityLog;
import io.lisops.foundation.integration.DependencyConfiguration;
import io.lisops.foundation.observability.MetricConfiguration;
import io.lisops.foundation.observability.TracePropagation;
import io.lisops.foundation.observability.TracingConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 显式装配所有运行角色共用的无设施运行基础。 */
@Configuration(proxyBeanMethods = false)
@Import({
        RuntimeConfiguration.class,
        DependencyConfiguration.class,
        ReadinessState.class,
        RuntimeIdentityLog.class,
        MetricConfiguration.class,
        TracingConfiguration.class,
        TracePropagation.class,
        ServletPlatformConfiguration.class
})
public class PlatformConfiguration {}
