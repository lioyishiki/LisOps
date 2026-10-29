package io.lisops.foundation.observability;

import io.lisops.foundation.config.RuntimeProperties;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 为 HTTP 与 gRPC 装配同一标准 SDK；外部 exporter 未配置时不声明已导出链路。 */
@Configuration(proxyBeanMethods = false)
public class TracingConfiguration {
    /**
     * 由单一 SDK 管理真实跨度、标准 W3C 传播和资源清理。
     *
     * @param runtime 当前服务公开运行身份
     * @param processors 显式登记的 SDK 处理器；未登记时不连接外部采集端
     * @return 由 Spring 统一关闭的 SDK 实例
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(OpenTelemetry.class)
    public OpenTelemetrySdk openTelemetry(RuntimeProperties runtime, ObjectProvider<SpanProcessor> processors) {
        var resource = Resource.create(Attributes.builder().put("service.name", "lisops-" + runtime.role())
                .put("service.version", "0.1.0-SNAPSHOT").put("service.instance.id", runtime.instanceId())
                .put("deployment.environment.name", runtime.environment()).build());
        var provider = SdkTracerProvider.builder().setResource(resource).setIdGenerator(new LegacyTraceIdGenerator());
        processors.orderedStream().forEach(provider::addSpanProcessor);
        return OpenTelemetrySdk.builder().setTracerProvider(provider.build())
                .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance())).build();
    }
}
