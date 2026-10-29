package io.lisops.foundation.integration;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 绑定外部依赖配置并启用周期任务，仅校验所有角色共用的诊断边界。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DependencyProperties.class)
@EnableScheduling
public class DependencyConfiguration {
    /**
     * 校验独立诊断令牌，设施配置交给实际选择的模块。
     *
     * @param properties 外部依赖地址、身份及有界超时配置
     */
    public DependencyConfiguration(DependencyProperties properties) { properties.validateDiagnosticToken(); }
}
