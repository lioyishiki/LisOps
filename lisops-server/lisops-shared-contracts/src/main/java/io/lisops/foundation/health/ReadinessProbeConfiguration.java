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

@Configuration(proxyBeanMethods = false)
public class ReadinessProbeConfiguration {
    @Bean DependencyProbe registryProbe(ServiceRegistry registry) {
        return new DependencyProbe("registry", registry::available);
    }

    @Bean DependencyProbe redisProbe(NamespacedRedis redis) {
        return new DependencyProbe("redis", redis::available);
    }

    @Bean
    @ConditionalOnProperty(name = "lisops.database.enabled", havingValue = "true")
    DependencyProbe databaseProbe(JdbcTemplate database) {
        return new DependencyProbe("database", () -> database.queryForObject("SELECT 1", Integer.class) == 1);
    }

    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe controlPlaneBrokerProbe(EventBroker broker) {
        return new DependencyProbe("broker", broker::available);
    }

    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "task-worker")
    DependencyProbe workerBrokerProbe(EventBroker broker) {
        return new DependencyProbe("broker", () -> broker.available() && broker.consumerAvailable());
    }

    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe aiProbe(AiDiagnosticClient ai) {
        return new DependencyProbe("ai", ai::health);
    }

    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe objectStoreProbe(ObjectStorage storage) {
        return new DependencyProbe("objects", storage::available);
    }

    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe metricsProbe(TimeSeriesClient metrics) {
        return new DependencyProbe("metrics", metrics::available);
    }
}
