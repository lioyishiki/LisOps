package io.lisops.foundation.autoconfigure;

import io.lisops.foundation.health.DependencyProbe;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.integration.DiscoveryFixtureController;
import io.lisops.foundation.registry.ServiceRegistry;
import io.lisops.foundation.remote.AgentRemoteConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** 装配官方发现与声明式内部调用，并保留项目环境边界。 */
@AutoConfiguration(after = PlatformAutoConfiguration.class)
@Import({
        ServiceRegistry.class,
        AgentRemoteConfiguration.class,
        DiscoveryFixtureController.class
})
public class DiscoveryRemoteAutoConfiguration {
    /**
     * 仅校验本模块实际启用的外部设施，未选择设施不参与启动裁决。
     *
     * @param dependencies 外部注入的设施配置，不公开认证材料
     */
    public DiscoveryRemoteAutoConfiguration(DependencyProperties dependencies) { dependencies.validateNacos(); }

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
