package io.lisops.foundation.integration;

import org.springframework.amqp.rabbit.connection.ConnectionNameStrategy;
import org.springframework.boot.autoconfigure.amqp.ConnectionFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 只补充官方 AMQP 属性未覆盖的协议边界，连接工厂与模板统一由官方自动配置管理。 */
@Configuration(proxyBeanMethods = false)
public class RabbitInfrastructureConfiguration {
    /**
     * 握手使用项目有界期限，恢复交给 Spring，避免与原生客户端形成两套恢复循环。
     *
     * @param dependencies 外部消息连接及握手期限
     * @return 应用于官方原生连接工厂的协议定制器
     */
    @Bean public ConnectionFactoryCustomizer rabbitProtocolLimits(DependencyProperties dependencies) {
        int handshakeTimeout = Math.toIntExact(dependencies.broker().timeout().toMillis());
        return factory -> {
            factory.setHandshakeTimeout(handshakeTimeout);
            factory.setAutomaticRecoveryEnabled(false);
            factory.setTopologyRecoveryEnabled(false);
        };
    }

    /**
     * 保留消息连接的固定诊断名称，供官方连接工厂配置器装配。
     *
     * @return 为本进程连接生成项目名称的官方命名策略
     */
    @Bean public ConnectionNameStrategy rabbitConnectionName() {
        return ignored -> "lisops-amqp";
    }
}
