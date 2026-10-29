package io.lisops.foundation.autoconfigure;

import io.lisops.foundation.health.DependencyProbe;
import io.lisops.foundation.integration.BaseEventConsumer;
import io.lisops.foundation.integration.BrokerFixtureController;
import io.lisops.foundation.integration.ConsumerFixtureController;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.integration.EventBroker;
import io.lisops.foundation.integration.RabbitInfrastructureConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** 装配官方消息模板、基础消费者及角色相关探测。 */
@AutoConfiguration(after = PlatformAutoConfiguration.class)
@Import({
        RabbitInfrastructureConfiguration.class,
        EventBroker.class,
        BaseEventConsumer.class,
        BrokerFixtureController.class,
        ConsumerFixtureController.class
})
public class AmqpAutoConfiguration {
    /**
     * 仅校验本模块实际启用的外部设施，未选择设施不参与启动裁决。
     *
     * @param dependencies 外部注入的设施配置，不公开认证材料
     */
    public AmqpAutoConfiguration(DependencyProperties dependencies) { dependencies.validateBroker(); }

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
}
