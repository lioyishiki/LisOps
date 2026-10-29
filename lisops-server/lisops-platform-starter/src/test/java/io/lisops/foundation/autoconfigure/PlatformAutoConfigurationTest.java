package io.lisops.foundation.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.health.ReadinessState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** 验证核心装配不要求未选择设施，且关键依赖缺席不会被当作就绪。 */
class PlatformAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(PlatformAutoConfiguration.class))
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
            .withPropertyValues("lisops.role=agent-gateway", "lisops.instance-id=test-core",
                    "lisops.environment=test", "lisops.http.host=127.0.0.1", "lisops.http.port=18080");

    /** 未选择数据库、AI 等设施时不要求其字段，缺失关键探测仍为 DOWN。 */
    @Test void coreStartsWithoutUnusedFacilitiesAndRemainsNotReady() {
        runner.withPropertyValues("lisops.dependencies.diagnostic-token=" + java.util.UUID.randomUUID())
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(RuntimeProperties.class).ai()).isNull();
                    assertThat(context.getBean(RuntimeProperties.class).database()).isNull();
                    assertThat(context.getBean(ReadinessState.class).status()).isEqualTo("DOWN");
                    assertThat(context.getBean(ReadinessState.class).diagnosticStates()).isEmpty();
                });
    }

    /** 通用诊断秘密缺失仍在启动阶段明确拒绝。 */
    @Test void missingCommonDiagnosticSecretRejectsStartup() {
        runner.run(context -> assertThat(context).hasFailed());
    }
}
