package io.lisops.agentgateway.config;

import io.lisops.foundation.configuration.DiscoveryRemoteConfiguration;
import io.lisops.foundation.configuration.PlatformConfiguration;
import io.lisops.foundation.configuration.RedisConfiguration;
import io.lisops.foundation.remote.AgentRemoteConfiguration;
import io.lisops.foundation.remote.TaskRemoteConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 显式选择探针网关的发现、Redis 及内部 Feign 客户端，框架能力由服务直接引入的官方依赖提供。 */
@Configuration(proxyBeanMethods = false)
@Import({
        PlatformConfiguration.class,
        DiscoveryRemoteConfiguration.class,
        AgentRemoteConfiguration.class,
        TaskRemoteConfiguration.Gateway.class,
        RedisConfiguration.class
})
public class InfrastructureConfiguration {}
