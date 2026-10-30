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
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 显式选择本服务所需的项目适配；连接和框架能力由服务直接引入的官方依赖提供。 */
@Configuration(proxyBeanMethods = false)
@Import({
        PlatformConfiguration.class,
        DiscoveryRemoteConfiguration.class,
        RedisConfiguration.class,
        BrowserSecurityConfiguration.class,
        MessagingConfiguration.class,
        DatabaseConfiguration.class,
        AiClientConfiguration.class,
        ObjectStorageConfiguration.class,
        TimeSeriesConfiguration.class
})
public class InfrastructureConfiguration {}
