package io.lisops.foundation.observability;

import io.lisops.foundation.config.RuntimeProperties;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SpanProcessor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/** 为手工装配的边界测试提供与生产相同的 SDK 配置，不注册全局静态实例。 */
public final class TracingTestSupport {
    /** 静态夹具入口不需要实例。 */
    private TracingTestSupport() {}

    /** @return 由调用方关闭、包含旧标识 SPI 和官方 W3C 传播器的隔离 SDK */
    public static OpenTelemetrySdk sdk() {
        var runtime = new RuntimeProperties("control-plane", "tracing-test", "test", null, null, null);
        return new TracingConfiguration().openTelemetry(runtime,
                new StaticListableBeanFactory().getBeanProvider(SpanProcessor.class));
    }

    /**
     * @param processor 当前测试独占的实际跨度处理器
     * @return 向指定处理器发布真实跨度的隔离 SDK，由调用方关闭
     */
    public static OpenTelemetrySdk sdk(SpanProcessor processor) {
        var processors = new StaticListableBeanFactory();
        processors.addBean("tracingTestProcessor", processor);
        var runtime = new RuntimeProperties("control-plane", "tracing-test", "test", null, null, null);
        return new TracingConfiguration().openTelemetry(runtime, processors.getBeanProvider(SpanProcessor.class));
    }
}
