package io.lisops.foundation.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.configuration.RedisConfiguration;
import io.lisops.foundation.security.SecurityRedis;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/** 固定共享资源所有权，防止新增业务重新创建 Redis 工厂。 */
class RedisInfrastructureConfigurationTest {
    /**
     * 验证命名空间视图和认证服务共享容器管理的唯一工厂，避免重复连接池与销毁责任。
     */
    @Test void namespaceViewsAndAuthenticationShareOneContainerOwnedFactory() {
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(RedisAutoConfiguration.class))
                .withUserConfiguration(DependencyConfiguration.class, RedisConfiguration.class, SecurityRedis.class)
                .withBean(RuntimeProperties.class, () -> new RuntimeProperties("control-plane", "test", "test", null, null, null))
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues("spring.config.import=classpath:foundation-redis.properties",
                        "lisops.role=control-plane",
                        "lisops.dependencies.diagnostic-token=synthetic-only-diagnostic-secret",
                        "lisops.dependencies.redis.host=redis.example.test", "lisops.dependencies.redis.port=6381",
                        "lisops.dependencies.redis.password=synthetic-only-redis-secret", "lisops.dependencies.redis.timeout=300ms")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(RedisConnectionFactory.class)
                            .hasSingleBean(LettuceConnectionFactory.class).hasSingleBean(StringRedisTemplate.class);
                    var factory = context.getBean(LettuceConnectionFactory.class);
                    var template = context.getBean(StringRedisTemplate.class);
                    var other = context.getBean(NamespacedRedis.class).forEnvironment("other-test");
                    var authentication = context.getBean(SecurityRedis.class);
                    assertThat(other).extracting("redis").isSameAs(template);
                    assertThat(authentication).extracting("redis").isSameAs(template);
                    assertThat(template.getConnectionFactory()).isSameAs(factory);
                    assertThat(factory.getHostName()).isEqualTo("redis.example.test");
                    assertThat(factory.getPort()).isEqualTo(6381);
                    assertThat(factory.getClientConfiguration().getCommandTimeout()).isEqualTo(Duration.ofMillis(300));
                    assertThat(factory.getClientConfiguration().getShutdownTimeout()).isEqualTo(Duration.ofMillis(100));
                    assertThat(factory.getClientConfiguration().getClientOptions()).hasValueSatisfying(options ->
                            assertThat(options.getSocketOptions().getConnectTimeout()).isEqualTo(Duration.ofMillis(300)));
                    String factoryConfiguration = context.getBeanFactory().getBeanDefinition("redisConnectionFactory").getFactoryBeanName();
                    assertThat(context.getBean(factoryConfiguration).getClass().getPackageName())
                            .isEqualTo(RedisAutoConfiguration.class.getPackageName());
                    String templateConfiguration = context.getBeanFactory().getBeanDefinition("stringRedisTemplate").getFactoryBeanName();
                    assertThat(context.getBean(templateConfiguration)).isInstanceOf(RedisAutoConfiguration.class);
                });
    }
}
