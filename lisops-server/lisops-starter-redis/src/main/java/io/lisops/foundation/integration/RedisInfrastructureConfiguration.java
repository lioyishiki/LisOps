package io.lisops.foundation.integration;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/** 集中创建每个进程唯一的 Redis 连接工厂，业务命名空间不拥有连接生命周期。 */
@Configuration(proxyBeanMethods = false)
public class RedisInfrastructureConfiguration {
    /**
     * 使用外部身份与显式连接/命令期限；初始化和销毁由 Spring 管理。
     *
     * @param dependencies 提供 Redis 地址、认证及连接和命令期限的外部依赖配置
     * @return 进程内共享且由容器管理生命周期的 Lettuce 连接工厂
     */
    @Bean public LettuceConnectionFactory redisConnectionFactory(DependencyProperties dependencies) {
        var settings = dependencies.redis();
        var server = new RedisStandaloneConfiguration(settings.host(), settings.port());
        server.setPassword(RedisPassword.of(settings.password()));
        var options = ClientOptions.builder().socketOptions(SocketOptions.builder().connectTimeout(settings.timeout()).build()).build();
        var client = LettuceClientConfiguration.builder().commandTimeout(settings.timeout()).clientOptions(options)
                .shutdownTimeout(Duration.ofMillis(100)).build();
        return new LettuceConnectionFactory(server, client);
    }

    /**
     * 文档缓存、认证和连接租约共用官方字符串模板，脚本仍由业务定义。
     *
     * @param factory 由容器管理的唯一共享 Redis 连接工厂
     * @return 供各业务命名空间复用的官方字符串模板
     */
    @Bean public StringRedisTemplate stringRedisTemplate(LettuceConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }
}
