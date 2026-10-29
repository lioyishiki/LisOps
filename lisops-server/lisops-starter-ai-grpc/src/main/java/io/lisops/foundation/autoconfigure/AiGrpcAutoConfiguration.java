package io.lisops.foundation.autoconfigure;

import io.lisops.foundation.grpc.AiDiagnosticClient;
import io.lisops.foundation.grpc.GrpcConfiguration;
import io.lisops.foundation.grpc.SyntheticDiagnosticController;
import io.lisops.foundation.health.DependencyProbe;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** 装配共享追踪 SDK 下的 AI 通道、测试入口和健康探测。 */
@AutoConfiguration(after = PlatformAutoConfiguration.class)
@Import({
        GrpcConfiguration.class,
        SyntheticDiagnosticController.class
})
public class AiGrpcAutoConfiguration {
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
