package io.lisops.foundation.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.security.SecurityRedis;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/** 固定共享资源所有权，防止新增业务重新创建 Redis 工厂。 */
class RedisInfrastructureConfigurationTest {
    /**
     * 验证命名空间视图和认证服务共享容器管理的唯一工厂，避免重复连接池与销毁责任。
     */
    @Test void namespaceViewsAndAuthenticationShareOneContainerOwnedFactory() {
        new ApplicationContextRunner().withUserConfiguration(RedisInfrastructureConfiguration.class)
                .withBean(DependencyProperties.class, () -> new DependencyProperties(null,
                        new DependencyProperties.Redis("redis.example.test", 6379, "synthetic-only", Duration.ofMillis(300)), null, null, null, null))
                .run(context -> {
                    assertThat(context).hasSingleBean(LettuceConnectionFactory.class).hasSingleBean(StringRedisTemplate.class);
                    var runtime = new RuntimeProperties("control-plane", "test", "test", null, null, null);
                    var template = context.getBean(StringRedisTemplate.class);
                    var cache = new NamespacedRedis(runtime, template, new ObjectMapper());
                    var other = cache.forEnvironment("other-test");
                    var authentication = new SecurityRedis(runtime, template);
                    assertThat(other).extracting("redis").isSameAs(template);
                    assertThat(authentication).extracting("redis").isSameAs(template);
                    assertThat(context.getBeansOfType(LettuceConnectionFactory.class)).hasSize(1);
                });
    }
}
