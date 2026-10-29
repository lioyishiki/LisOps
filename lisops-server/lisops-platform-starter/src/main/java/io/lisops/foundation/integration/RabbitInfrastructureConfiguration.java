package io.lisops.foundation.integration;

import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 每个进程共用官方 AMQP 连接管理，禁止业务再维护原生连接重建。 */
@Configuration(proxyBeanMethods = false)
public class RabbitInfrastructureConfiguration {
    /**
     * 设置外部身份、有界握手和关联确认/退回，重连交给 Spring。
     * @param dependencies 外部消息身份、虚拟主机和连接期限
     * @return 进程唯一的官方缓存连接工厂
     */
    @Bean public CachingConnectionFactory rabbitConnectionFactory(DependencyProperties dependencies) {
        var settings = dependencies.broker();
        var nativeFactory = new com.rabbitmq.client.ConnectionFactory();
        nativeFactory.setHost(settings.host());
        nativeFactory.setPort(settings.port());
        nativeFactory.setUsername(settings.username());
        nativeFactory.setPassword(settings.password());
        nativeFactory.setVirtualHost(settings.vhost());
        int timeout = Math.toIntExact(settings.timeout().toMillis());
        nativeFactory.setConnectionTimeout(timeout);
        nativeFactory.setHandshakeTimeout(timeout);
        nativeFactory.setChannelRpcTimeout(timeout);
        nativeFactory.setRequestedHeartbeat(5);
        nativeFactory.setAutomaticRecoveryEnabled(false);
        nativeFactory.setTopologyRecoveryEnabled(false);
        var factory = new CachingConnectionFactory(nativeFactory);
        factory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        factory.setPublisherReturns(true);
        factory.setConnectionNameStrategy(ignored -> "lisops-amqp");
        return factory;
    }

    /**
     * mandatory 与关联确认共同裁决路由结果；业务数据库重试不由模板重试。
     * @param factory 由 Spring 管理生命周期的消息连接工厂
     * @return 不启用业务重试的进程共享消息模板
     */
    @Bean public RabbitTemplate rabbitTemplate(CachingConnectionFactory factory) {
        var template = new RabbitTemplate(factory);
        template.setMandatory(true);
        return template;
    }
}
