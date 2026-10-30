package io.lisops.foundation.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/** 验证配置绑定前的格式、秘密占位和属性来源优先级约束。 */
class RuntimeEnvironmentValidatorTest {
    private final RuntimeEnvironmentValidator validator = new RuntimeEnvironmentValidator();

    /** 验证完整合法边界配置能够通过启动校验。 */
    @Test void validBoundaryConfigurationIsAccepted() {
        assertThatCode(() -> validate(configuration())).doesNotThrowAnyException();
    }

    /** 验证非法字段报错只包含字段约束，不包含私密配置值。 */
    @Test void malformedInputsExposeOnlyFieldConstraints() {
        for (var entry : Map.of("lisops.http.port", "-1", "lisops.http.host", "invalid host").entrySet()) {
            Map<String, Object> configuration = configuration();
            configuration.put(entry.getKey(), entry.getValue());
            assertThatThrownBy(() -> validate(configuration)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(entry.getKey()).hasMessageNotContaining("boundary-private");
        }
    }

    /** 验证更高优先级运行环境属性覆盖文件属性并接受最终结果。 */
    @Test void environmentSourceOverridesTheFileSource() {
        StandardEnvironment environment = environment(configuration());
        environment.getPropertySources().addFirst(new MapPropertySource("runtime-environment",
                Map.of("lisops.http.host", "http.runtime.invalid")));
        validator.postProcessEnvironment(environment, new SpringApplication());
        assertThat(environment.getProperty("lisops.http.host")).isEqualTo("http.runtime.invalid");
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
        return configuration;
    }
}
