package io.lisops.foundation.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.integration.NamespacedRedis;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** 验证选择 Redis 后只校验本设施，缺失或非法字段仍阻止启动。 */
class RedisConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(RedisAutoConfiguration.class))
            .withUserConfiguration(PlatformConfiguration.class, RedisConfiguration.class)
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
            .withPropertyValues("spring.config.import=classpath:foundation-redis.properties",
                    "lisops.role=agent-gateway", "lisops.instance-id=test-redis",
                    "lisops.environment=test", "lisops.http.host=127.0.0.1", "lisops.http.port=18080",
                    "lisops.dependencies.diagnostic-token=" + java.util.UUID.randomUUID());

    /** 只提供选用 Redis 即可完成装配，无需 broker、store、metrics 或 AI。 */
    @Test void selectedRedisDoesNotRequireOtherFacilities() {
        runner.withPropertyValues("lisops.dependencies.redis.host=127.0.0.1", "lisops.dependencies.redis.port=6379",
                "lisops.dependencies.redis.password=" + java.util.UUID.randomUUID(),
                "lisops.dependencies.redis.timeout=100ms")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(NamespacedRedis.class));
    }

    /** 设施已经选择时，不能因删去连接配置而退回无客户端成功。 */
    @Test void missingSelectedRedisRejectsStartup() {
        runner.run(context -> assertThat(context).hasFailed());
    }

    /** 保留外部认证、主机和期限的原严格校验。 */
    @Test void selectedRedisRejectsPlaceholderSecrets() {
        runner.withPropertyValues("lisops.dependencies.redis.host=127.0.0.1", "lisops.dependencies.redis.port=6379",
                "lisops.dependencies.redis.password=changeme", "lisops.dependencies.redis.timeout=100ms")
                .run(context -> assertThat(context).hasFailed());
    }

    /**
     * 官方属性映射不能绕过项目对外部地址、端口和连接期限的严格边界。
     *
     * @param host 无效地址或边界校验所需的有效主机名
     * @param port 待验证的 TCP 端口
     * @param timeout 待验证的外部命令及连接期限
     */
    @ParameterizedTest
    @CsvSource({"bad_host,6379,100ms", "localhost,0,100ms", "localhost,65536,100ms",
            "localhost,6379,99ms", "localhost,6379,5001ms"})
    void selectedRedisRejectsInvalidExternalSettings(String host, int port, String timeout) {
        runner.withPropertyValues("lisops.dependencies.redis.host=" + host,
                "lisops.dependencies.redis.port=" + port,
                "lisops.dependencies.redis.password=synthetic-only-redis-secret",
                "lisops.dependencies.redis.timeout=" + timeout)
                .run(context -> assertThat(context).hasFailed());
    }
}
