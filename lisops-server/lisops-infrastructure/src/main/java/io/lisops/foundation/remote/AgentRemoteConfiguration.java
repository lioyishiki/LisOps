package io.lisops.foundation.remote;

import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.context.annotation.Configuration;

/** 由控制面和探针网关显式导入内部 Feign 客户端，未调用探针业务的角色不装配这些客户端。 */
@Configuration(proxyBeanMethods = false)
@EnableFeignClients(clients = {AgentRemoteApis.Control.class, AgentRemoteApis.Metrics.class,
        AgentRemoteApis.Probe.class, AgentRemoteApis.Evidence.class,
        AgentRemoteApis.OwnerProbe.class, AgentRemoteApis.OwnerEvidence.class})
public class AgentRemoteConfiguration {}
