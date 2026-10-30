package io.lisops.controlplane.infrastructure.ai;

import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.observability.TracePropagation;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

/** 装配 AI gRPC 客户端、明确传输策略及共享追踪 SDK，统一管理通道关闭。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GrpcTlsProperties.class)
public class GrpcConfiguration {
    private final Environment environment;

    /** @param environment 明确决定本地回环传输例外的已激活 profile */
    public GrpcConfiguration(Environment environment) { this.environment = environment; }

    /**
     * 将启动装配与客户端协议行为分离，并复用唯一追踪 SDK。
     *
     * @param runtime AI 地址及服务角色
     * @param registry 既有低基数 RPC 指标注册表
     * @param tls 外部双向 TLS 材料
     * @param tracing HTTP 与 RPC 共享的标准 SDK 传播边界
     * @return 由 Spring 关闭的实际 AI 客户端
     * @throws IllegalArgumentException 明文目标违反明确回环策略，或 TLS 材料缺失、无效
     */
    @Bean(destroyMethod = "close")
    public AiDiagnosticClient aiDiagnosticClient(RuntimeProperties runtime, MeterRegistry registry,
                                                GrpcTlsProperties tls, TracePropagation tracing) {
        var policy = environment.acceptsProfiles(Profiles.of("local", "foundation-test"))
                ? AiDiagnosticClient.TransportPolicy.LOCAL_LOOPBACK : AiDiagnosticClient.TransportPolicy.TLS;
        var settings = new AiDiagnosticClient.ClientConfiguration(runtime.ai(), runtime.role(), policy, tls);
        return new AiDiagnosticClient(settings, registry, tracing);
    }
}
