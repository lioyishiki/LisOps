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
    /**
     * 提供服务注册中心可用性探测。
     *
     * @param registry 按当前环境注册及发现健康服务实例的组件
     * @return 以 registry 命名的服务注册可用性探测
     */
    @Bean DependencyProbe registryProbe(ServiceRegistry registry) {
        return new DependencyProbe("registry", registry::available);
    }

    /**
     * 提供 Redis 连通性探测。
     *
     * @param redis 使用当前环境前缀的严格缓存客户端
     * @return 以 redis 命名的缓存连通性探测
     */
    @Bean DependencyProbe redisProbe(NamespacedRedis redis) {
        return new DependencyProbe("redis", redis::available);
    }

    /**
     * 仅在数据库启用时执行轻量 SQL 检查连接。
     *
     * @param database 访问当前 schema 的参数化运行账号 JDBC 组件
     * @return 执行轻量 SELECT 1 的数据库可用性探测
     */
    @Bean
    @ConditionalOnProperty(name = "lisops.database.enabled", havingValue = "true")
    DependencyProbe databaseProbe(JdbcTemplate database) {
        return new DependencyProbe("database", () -> database.queryForObject("SELECT 1", Integer.class) == 1);
    }

    /**
     * 为控制面检查消息连接可用性。
     *
     * @param broker 提供发布确认、死信及消费者登记的消息组件
     * @return 仅检查控制面消息连接的 broker 探测
     */
    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe controlPlaneBrokerProbe(EventBroker broker) {
        return new DependencyProbe("broker", broker::available);
    }

    /**
     * 为任务服务同时检查消息连接和消费者注册状态。
     *
     * @param broker 提供发布确认、死信及消费者登记的消息组件
     * @return 同时检查连接和消费者登记的 broker 探测
     */
    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "task-worker")
    DependencyProbe workerBrokerProbe(EventBroker broker) {
        return new DependencyProbe("broker", () -> broker.available() && broker.consumerAvailable());
    }

    /**
     * 为控制面检查 AI gRPC 服务健康状态。
     *
     * @param ai 可取消且受调用期限约束的 AI gRPC 客户端
     * @return 使用 AI 健康 RPC 的可用性探测
     */
    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe aiProbe(AiDiagnosticClient ai) {
        return new DependencyProbe("ai", ai::health);
    }

    /**
     * 为控制面检查对象存储访问能力。
     *
     * @param storage 只允许项目作用域桶和相对路径的对象存储客户端
     * @return 验证对象存储访问能力的 objects 探测
     */
    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe objectStoreProbe(ObjectStorage storage) {
        return new DependencyProbe("objects", storage::available);
    }

    /**
     * 为控制面检查时序数据库健康入口。
     *
     * @param metrics 时序数据库基础写入与查询客户端
     * @return 请求时序健康入口的 metrics 探测
     */
    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe metricsProbe(TimeSeriesClient metrics) {
        return new DependencyProbe("metrics", metrics::available);
    }
}
