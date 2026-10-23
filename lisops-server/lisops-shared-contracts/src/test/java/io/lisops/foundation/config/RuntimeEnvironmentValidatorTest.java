package io.lisops.foundation.config;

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

class RuntimeEnvironmentValidatorTest {
    private final RuntimeEnvironmentValidator validator = new RuntimeEnvironmentValidator();

    @Test void validBoundaryConfigurationIsAccepted() {
        assertThatCode(() -> validate(configuration())).doesNotThrowAnyException();
    }

    @Test void malformedInputsExposeOnlyFieldConstraints() {
        for (var entry : Map.of("lisops.http.port", "-1", "lisops.ai.deadline", "-1ms",
                "lisops.ai.target", "invalid-target", "lisops.database.url", "").entrySet()) {
            Map<String, Object> configuration = configuration();
            configuration.put(entry.getKey(), entry.getValue());
            assertThatThrownBy(() -> validate(configuration)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(entry.getKey()).hasMessageNotContaining("boundary-private");
        }
    }

    @Test void placeholderAndMissingSecretsAreRejectedBeforeBinding() {
        for (String secret : new String[]{"", "changeme", "<runtime-secret>", "replace_me"}) {
            Map<String, Object> configuration = configuration();
            configuration.put("lisops.database.password", secret);
            assertThatThrownBy(() -> validate(configuration)).hasMessageContaining("lisops.database.password");
        }
    }

    @Test void environmentSourceOverridesTheFileSource() {
        StandardEnvironment environment = environment(configuration());
        environment.getPropertySources().addFirst(new MapPropertySource("runtime-environment",
                Map.of("lisops.ai.target", "https://ai.runtime.invalid:443")));
        validator.postProcessEnvironment(environment, new SpringApplication());
        assertThat(environment.getProperty("lisops.ai.target")).isEqualTo("https://ai.runtime.invalid:443");
    }

    private void validate(Map<String, Object> configuration) {
        validator.postProcessEnvironment(environment(configuration), new SpringApplication());
    }

    private static StandardEnvironment environment(Map<String, Object> configuration) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("file", configuration));
        return environment;
    }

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
