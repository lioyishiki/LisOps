package io.lisops.foundation.observability;

import io.lisops.foundation.config.RuntimeProperties;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.opentelemetry.OpenTelemetryAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;

/** 验证项目 SDK 与 Boot 自动配置共同装载时仍保持单一生命周期和标准传播器。 */
class TracingConfigurationTest {
    /** 同一应用上下文只装配一个 SDK，显式处理器接收真实根跨度及公开资源身份。 */
    @Test void bootBacksOffAndUsesOneManagedSdk() {
        var exporter = InMemorySpanExporter.create();
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(OpenTelemetryAutoConfiguration.class))
                .withBean(RuntimeProperties.class, () -> new RuntimeProperties("control-plane", "sdk-instance", "test", null, null, null))
                .withBean(SpanProcessor.class, () -> SimpleSpanProcessor.create(exporter))
                .withUserConfiguration(TracingConfiguration.class, TracePropagation.class).run(context -> {
                    assertThat(context).hasSingleBean(OpenTelemetry.class).hasSingleBean(OpenTelemetrySdk.class);
                    var telemetry = context.getBean(OpenTelemetry.class);
                    assertThat(context.getBean(TracePropagation.class).telemetry()).isSameAs(telemetry);
                    telemetry.getTracer("configuration-test").spanBuilder("configured-root").startSpan().end();
                    assertThat(exporter.getFinishedSpanItems()).hasSize(1);
                    var span = exporter.getFinishedSpanItems().getFirst();
                    assertThat(span.getParentSpanContext().isValid()).isFalse();
                    assertThat(span.getResource().getAttributes().asMap()).containsEntry(
                            io.opentelemetry.api.common.AttributeKey.stringKey("service.name"), "lisops-control-plane");
                    assertThat(telemetry.getPropagators().getTextMapPropagator().fields()).containsExactly("traceparent", "tracestate");
                });
    }
}
