package io.lisops.foundation.health;

import io.lisops.foundation.grpc.AiDiagnosticClient;
import io.lisops.foundation.integration.EventBroker;
import io.lisops.foundation.integration.NamespacedRedis;
import io.lisops.foundation.integration.ObjectStorage;
import io.lisops.foundation.integration.TimeSeriesClient;
import io.lisops.foundation.registry.ServiceRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** 为不同服务角色装配必要依赖的可用性探测函数。 */
@Configuration(proxyBeanMethods = false)
public class ReadinessProbeConfiguration {
    /** 提供服务注册中心可用性探测。 */
    @Bean DependencyProbe registryProbe(ServiceRegistry registry) {
        return new DependencyProbe("registry", registry::available);
    }

    /** 提供 Redis 连通性探测。 */
    @Bean DependencyProbe redisProbe(NamespacedRedis redis) {
        return new DependencyProbe("redis", redis::available);
    }

    /** 仅在数据库启用时执行轻量 SQL 检查连接。 */
    @Bean
    @ConditionalOnProperty(name = "lisops.database.enabled", havingValue = "true")
    DependencyProbe databaseProbe(JdbcTemplate database) {
        return new DependencyProbe("database", () -> database.queryForObject("SELECT 1", Integer.class) == 1);
    }

    /** 为控制面检查消息连接可用性。 */
    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe controlPlaneBrokerProbe(EventBroker broker) {
        return new DependencyProbe("broker", broker::available);
    }

    /** 为任务服务同时检查消息连接和消费者注册状态。 */
    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "task-worker")
    DependencyProbe workerBrokerProbe(EventBroker broker) {
        return new DependencyProbe("broker", () -> broker.available() && broker.consumerAvailable());
    }

    /** 为控制面检查 AI gRPC 服务健康状态。 */
    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe aiProbe(AiDiagnosticClient ai) {
        return new DependencyProbe("ai", ai::health);
    }

    /** 为控制面检查对象存储访问能力。 */
    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe objectStoreProbe(ObjectStorage storage) {
        return new DependencyProbe("objects", storage::available);
    }

    /** 为控制面检查时序数据库健康入口。 */
    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe metricsProbe(TimeSeriesClient metrics) {
        return new DependencyProbe("metrics", metrics::available);
    }
}
