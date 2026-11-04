package io.lisops.taskworker.config;

import io.lisops.foundation.configuration.DatabaseConfiguration;
import io.lisops.foundation.configuration.DiscoveryRemoteConfiguration;
import io.lisops.foundation.configuration.MessagingConfiguration;
import io.lisops.foundation.configuration.PlatformConfiguration;
import io.lisops.foundation.remote.TaskRemoteConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 显式选择本服务所需的项目适配；连接和框架能力由服务直接引入的官方依赖提供。 */
@Configuration(proxyBeanMethods = false)
@Import({
        PlatformConfiguration.class,
        DiscoveryRemoteConfiguration.class,
        MessagingConfiguration.class,
        TaskRemoteConfiguration.Worker.class,
        DatabaseConfiguration.class
})
public class InfrastructureConfiguration {}
