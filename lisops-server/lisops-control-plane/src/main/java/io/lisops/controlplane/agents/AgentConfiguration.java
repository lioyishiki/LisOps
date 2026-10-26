package io.lisops.controlplane.agents;

import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.config.RuntimeProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods=false)
@EnableConfigurationProperties(AgentServiceProperties.class)
public class AgentConfiguration {
    public AgentConfiguration(AgentServiceProperties properties, RuntimeProperties runtime) {
        properties.validate();
        if (properties.internalHttpLoopback()) properties.internalEndpoint(runtime.http().host(),runtime.http().port(),"/");
    }
}
