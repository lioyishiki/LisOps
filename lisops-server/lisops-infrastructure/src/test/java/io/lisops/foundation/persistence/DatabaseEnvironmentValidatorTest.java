package io.lisops.foundation.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/** 验证配置绑定前的格式、秘密占位和属性来源优先级约束。 */
class DatabaseEnvironmentValidatorTest {
    private final DatabaseEnvironmentValidator validator = new DatabaseEnvironmentValidator();

    /** 验证完整合法边界配置能够通过启动校验。 */
    @Test void validBoundaryConfigurationIsAccepted() {
        assertThatCode(() -> validate(configuration())).doesNotThrowAnyException();
    }

    /** 验证非法字段报错只包含字段约束，不包含私密配置值。 */
    @Test void malformedInputsExposeOnlyFieldConstraints() {
        for (var entry : Map.of("lisops.database.maximum-pool-size", "0", "lisops.database.connection-timeout", "-1ms",
                "lisops.database.schema", "invalid schema", "lisops.database.url", "").entrySet()) {
            Map<String, Object> configuration = configuration();
            configuration.put(entry.getKey(), entry.getValue());
            assertThatThrownBy(() -> validate(configuration)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(entry.getKey()).hasMessageNotContaining("boundary-private");
        }
    }

    /** 验证空密码和常见占位密码在属性绑定前即被拒绝。 */
    @Test void placeholderAndMissingSecretsAreRejectedBeforeBinding() {
        for (String secret : new String[]{"", "changeme", "<runtime-secret>", "replace_me"}) {
            Map<String, Object> configuration = configuration();
            configuration.put("lisops.database.password", secret);
            assertThatThrownBy(() -> validate(configuration)).hasMessageContaining("lisops.database.password");
        }
    }

    /** 验证更高优先级运行环境属性覆盖文件属性并接受最终结果。 */
    @Test void environmentSourceOverridesTheFileSource() {
        StandardEnvironment environment = environment(configuration());
        environment.getPropertySources().addFirst(new MapPropertySource("runtime-environment",
                Map.of("lisops.database.schema", "runtime_schema")));
        validator.postProcessEnvironment(environment, new SpringApplication());
        assertThat(environment.getProperty("lisops.database.schema")).isEqualTo("runtime_schema");
    }

    /**
     * 在指定属性环境上调用真实配置后处理器。
     *
     * @param configuration 需要交给配置后处理器检查的完整或故意非法属性集合
     */
    private void validate(Map<String, Object> configuration) {
        validator.postProcessEnvironment(environment(configuration), new SpringApplication());
    }

    /**
     * 构造装入测试文件来源属性的标准环境。
     *
     * @param configuration 模拟配置文件来源的独立属性集合
     * @return 以指定属性集为独立文件来源的标准 Spring 测试环境
     */
    private static StandardEnvironment environment(Map<String, Object> configuration) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("file", configuration));
        return environment;
    }

    /**
     * 生成使用保留测试域名及随机认证材料的完整合法配置。
     *
     * @return 采用保留测试域名及随机凭据的完整合法边界配置映射
     */
    private static Map<String, Object> configuration() {
        Map<String, Object> configuration = new HashMap<>();
        configuration.put("lisops.role", "control-plane");
        configuration.put("lisops.instance-id", "test-instance");
        configuration.put("lisops.environment", "test");
        configuration.put("lisops.http.host", "http.invalid");
        configuration.put("lisops.http.port", "443");
        configuration.put("lisops.ai.target", "https://ai.file.invalid:443");
        configuration.put("lisops.ai.deadline", "500ms");
        configuration.put("lisops.database.enabled", "true");
        configuration.put("lisops.database.migrate", "true");
        configuration.put("lisops.database.url", "jdbc:postgresql://database.invalid/test");
        configuration.put("lisops.database.username", "runtime_test");
        configuration.put("lisops.database.password", UUID.randomUUID().toString());
        configuration.put("lisops.database.migration-username", "migration_test");
        configuration.put("lisops.database.migration-password", UUID.randomUUID().toString());
        configuration.put("lisops.database.schema", "test_foundation");
        configuration.put("lisops.database.maximum-pool-size", "4");
        configuration.put("lisops.database.connection-timeout", "500ms");
        configuration.put("lisops.database.migration-lock-timeout", "2s");
        return configuration;
    }
}
