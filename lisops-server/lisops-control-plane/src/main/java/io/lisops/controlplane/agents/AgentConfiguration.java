package io.lisops.controlplane.agents;

import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.config.RuntimeProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 校验探针内部通信配置，限制开发环境的明文回环例外。 */
@Configuration(proxyBeanMethods=false)
@EnableConfigurationProperties(AgentServiceProperties.class)
public class AgentConfiguration {
    /** 启动时校验服务身份和内部端点，显式回环例外仍需满足监听地址约束。 */
    public AgentConfiguration(AgentServiceProperties properties, RuntimeProperties runtime) {
        properties.validate();
        if (properties.internalHttpLoopback()) properties.internalEndpoint(runtime.http().host(),runtime.http().port(),"/");
    }
}
