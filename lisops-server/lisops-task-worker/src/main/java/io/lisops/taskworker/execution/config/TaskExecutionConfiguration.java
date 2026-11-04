package io.lisops.taskworker.execution.config;

import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.taskworker.execution.mapper.TaskInboxMapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 显式登记业务 MyBatis 映射及内部机器身份，避免扫描其他运行角色。 */
@Configuration(proxyBeanMethods = false)
@MapperScan(basePackageClasses = TaskInboxMapper.class)
@EnableConfigurationProperties(AgentServiceProperties.class)
public class TaskExecutionConfiguration {
    /** 启动即验证专用内部机器身份，禁止首次派发时才发现空配置。 @param identity 内部机器身份 */
    public TaskExecutionConfiguration(AgentServiceProperties identity) { identity.validate(); }
}
