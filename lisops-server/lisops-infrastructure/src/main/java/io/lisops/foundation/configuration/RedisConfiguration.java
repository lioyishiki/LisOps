package io.lisops.foundation.configuration;

import io.lisops.foundation.health.DependencyProbe;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.integration.NamespacedRedis;
import io.lisops.foundation.integration.RedisFixtureController;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** 在官方 Redis 自动配置之上校验项目边界，装配命名空间缓存及其可用性探测。 */
@Configuration(proxyBeanMethods = false)
@Import({
        NamespacedRedis.class,
        RedisFixtureController.class
})
public class RedisConfiguration {
    /**
     * 仅校验本模块实际启用的外部设施，未选择设施不参与启动裁决。
     *
     * @param dependencies 外部注入的设施配置，不公开认证材料
     */
    public RedisConfiguration(DependencyProperties dependencies) { dependencies.validateRedis(); }

    /**
     * 提供 Redis 连通性探测。
     *
     * @param redis 使用当前环境前缀的严格缓存客户端
     * @return 以 redis 命名的缓存连通性探测
     */
    @Bean DependencyProbe redisProbe(NamespacedRedis redis) {
        return new DependencyProbe("redis", redis::available);
    }
}
