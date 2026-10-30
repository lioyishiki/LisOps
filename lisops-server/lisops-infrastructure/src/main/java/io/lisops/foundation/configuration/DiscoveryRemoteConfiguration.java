package io.lisops.foundation.configuration;

import com.alibaba.cloud.nacos.registry.NacosRegistrationCustomizer;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.health.DependencyProbe;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.integration.DiscoveryFixtureController;
import io.lisops.foundation.registry.ServiceRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

/** 装配各运行角色共用的官方服务发现、注册协议及环境边界，不启用业务 Feign 客户端。 */
@Configuration(proxyBeanMethods = false)
@Import({
        ServiceRegistry.class,
        DiscoveryFixtureController.class
})
public class DiscoveryRemoteConfiguration {
    /**
     * 仅校验本模块实际启用的外部设施，未选择设施不参与启动裁决。
     *
     * @param dependencies 外部注入的设施配置，不公开认证材料
     */
    public DiscoveryRemoteConfiguration(DependencyProperties dependencies) { dependencies.validateNacos(); }

    /**
     * 所有发现角色共用注册协议约束，不因是否使用 Feign 而改变公开实例的安全标记。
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

    /**
     * 提供服务注册中心可用性探测。
     *
     * @param registry 按当前环境注册及发现健康服务实例的组件
     * @return 以 registry 命名的服务注册可用性探测
     */
    @Bean DependencyProbe registryProbe(ServiceRegistry registry) {
        return new DependencyProbe("registry", registry::available);
    }

    /**
     * 保留诊断入口的实时注册错误码查询，核心无需依赖 Nacos 类型。
     *
     * @param registry 当前环境的官方服务发现适配
     * @return 与拆分前相同的固定错误码查询
     */
    @Bean java.util.function.Supplier<String> registryFailureCode(ServiceRegistry registry) {
        return registry::failureCode;
    }
}
