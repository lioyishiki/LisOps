package io.lisops.foundation.integration;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 绑定外部依赖配置并启用周期任务，启动时先校验所有必要依赖边界。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DependencyProperties.class)
@EnableScheduling
public class DependencyConfiguration {
    /**
     * 校验依赖地址、凭据及超时配置，不允许占位配置进入运行阶段。
     *
     * @param properties 外部依赖地址、身份及有界超时配置
     */
    public DependencyConfiguration(DependencyProperties properties) { properties.validate(); }
}
