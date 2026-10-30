package io.lisops.foundation.remote;

import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Bean;
import com.alibaba.cloud.nacos.registry.NacosRegistrationCustomizer;
import io.lisops.foundation.config.RuntimeProperties;
import org.springframework.core.env.Environment;

/** 注册实际使用的内部声明式客户端，具体业务仍由各服务适配。 */
@Configuration(proxyBeanMethods = false)
@EnableFeignClients(clients = {AgentRemoteApis.Control.class, AgentRemoteApis.Metrics.class,
        AgentRemoteApis.Probe.class, AgentRemoteApis.Evidence.class,
        AgentRemoteApis.OwnerProbe.class, AgentRemoteApis.OwnerEvidence.class})
public class AgentRemoteConfiguration {
    /**
     * 仅显式回环开发配置可登记明文实例，生产默认登记 HTTPS。
     *
     * @param runtime 当前服务的监听地址，用于约束明文开发入口只能绑定回环地址
     * @param environment 提供显式内部回环 HTTP 开关的 Spring 环境
     * @return 注册前设置安全传输标志及元数据的定制器，非法明文监听地址会被拒绝
     */
    @Bean public NacosRegistrationCustomizer serviceTransport(RuntimeProperties runtime, Environment environment) {
        return registration -> {
            boolean local = environment.getProperty("lisops.agent.internal-http-loopback", Boolean.class, false);
            if (local && !java.util.Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(runtime.http().host()))
                throw new IllegalArgumentException("Internal HTTP requires loopback");
            registration.getNacosDiscoveryProperties().setSecure(!local);
            registration.getMetadata().put("secure", Boolean.toString(!local));
        };
    }
}
