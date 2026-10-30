package io.lisops.controlplane.infrastructure.ai;

import io.lisops.foundation.health.DependencyProbe;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 装配共享追踪 SDK 下的 AI 通道、测试入口和健康探测。 */
@Configuration(proxyBeanMethods = false)
@Import({
        GrpcConfiguration.class,
        SyntheticDiagnosticController.class
})
public class AiClientConfiguration {
    /**
     * 为控制面检查 AI gRPC 服务健康状态。
     *
     * @param ai 可取消且受调用期限约束的 AI gRPC 客户端
     * @return 使用 AI 健康 RPC 的可用性探测
     */
    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe aiProbe(AiDiagnosticClient ai) {
        return new DependencyProbe("ai", ai::health);
    }
}
