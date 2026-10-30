package io.lisops.foundation.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 启用共享运行配置绑定，供各 Java 服务按相同属性契约启动。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RuntimeProperties.class)
public class RuntimeConfiguration {}
