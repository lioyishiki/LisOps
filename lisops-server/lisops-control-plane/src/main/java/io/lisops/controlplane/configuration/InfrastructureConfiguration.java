package io.lisops.controlplane.configuration;

import io.lisops.controlplane.infrastructure.ai.AiClientConfiguration;
import io.lisops.controlplane.infrastructure.storage.ObjectStorageConfiguration;
import io.lisops.controlplane.infrastructure.timeseries.TimeSeriesConfiguration;
import io.lisops.foundation.configuration.BrowserSecurityConfiguration;
import io.lisops.foundation.configuration.DatabaseConfiguration;
import io.lisops.foundation.configuration.DiscoveryRemoteConfiguration;
import io.lisops.foundation.configuration.MessagingConfiguration;
import io.lisops.foundation.configuration.PlatformConfiguration;
import io.lisops.foundation.configuration.RedisConfiguration;
import io.lisops.foundation.remote.AgentRemoteConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 显式选择控制面设施及探针业务 Feign 客户端，连接和框架能力由服务直接引入的官方依赖提供。 */
@Configuration(proxyBeanMethods = false)
@Import({
        PlatformConfiguration.class,
        DiscoveryRemoteConfiguration.class,
        AgentRemoteConfiguration.class,
        RedisConfiguration.class,
        BrowserSecurityConfiguration.class,
        MessagingConfiguration.class,
        DatabaseConfiguration.class,
        AiClientConfiguration.class,
        ObjectStorageConfiguration.class,
        TimeSeriesConfiguration.class
})
public class InfrastructureConfiguration {}
