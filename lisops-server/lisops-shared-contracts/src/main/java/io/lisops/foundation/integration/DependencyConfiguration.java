package io.lisops.foundation.integration;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DependencyProperties.class)
@EnableScheduling
public class DependencyConfiguration {
    public DependencyConfiguration(DependencyProperties properties) { properties.validate(); }
}
