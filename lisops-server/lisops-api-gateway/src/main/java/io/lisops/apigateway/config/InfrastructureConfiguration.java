package io.lisops.apigateway.config;

import io.lisops.apigateway.runtime.ReactiveGatewayConfiguration;
import io.lisops.foundation.configuration.DiscoveryRemoteConfiguration;
import io.lisops.foundation.configuration.PlatformConfiguration;
import io.lisops.foundation.configuration.RedisConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 显式选择本服务所需的项目适配；连接和框架能力由服务直接引入的官方依赖提供。 */
@Configuration(proxyBeanMethods = false)
@Import({
        PlatformConfiguration.class,
        DiscoveryRemoteConfiguration.class,
        RedisConfiguration.class,
        ReactiveGatewayConfiguration.class
})
public class InfrastructureConfiguration {}
