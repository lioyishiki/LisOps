package io.lisops.foundation.integration;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.registry.ServiceRegistry;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 仅供控制面基础测试的服务发现设施联调入口。 */
@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
@RequestMapping("/internal/foundation")
public class DiscoveryFixtureController {
    private final ServiceRegistry registry;

    /**
     * 仅暴露本设施的隔离联调能力。
     *
     * @param registry 本设施现有客户端，资源生命周期由 Spring 管理
     */
    public DiscoveryFixtureController(ServiceRegistry registry) { this.registry = registry; }

    /**
     * 返回当前环境控制面健康实例的公开元数据。
     *
     * @return 当前环境健康控制面实例元数据列表，未发现实例时列表为空
     * @throws Exception 健康控制面实例的服务发现请求失败
     */
    @PostMapping("/discovery")
    public ApiResponse<?> discovery() throws Exception {
        var instances = registry.instances("control-plane").stream().map(instance -> instance.getMetadata()).toList();
        return ApiResponse.success(Map.of("instances", instances));
    }
}
