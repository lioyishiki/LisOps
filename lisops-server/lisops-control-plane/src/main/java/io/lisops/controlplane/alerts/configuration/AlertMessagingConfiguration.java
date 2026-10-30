package io.lisops.controlplane.alerts.configuration;

import io.lisops.foundation.config.RuntimeProperties;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 由官方管理器在首次连接及重连后声明告警拓扑，逐次发布不自动修复绑定漂移。 */
@Configuration(proxyBeanMethods = false)
public class AlertMessagingConfiguration {
    /**
     * 创建只负责显式归属拓扑的官方管理器。
     *
     * @param factory 进程共享的消息连接工厂
     * @return 自动参与 Spring 连接生命周期的声明管理器
     */
    @Bean
    public RabbitAdmin alertRabbitAdmin(ConnectionFactory factory) {
        var admin = new RabbitAdmin(factory);
        admin.setExplicitDeclarationsOnly(true);
        return admin;
    }

    /**
     * 定义环境隔离的持久交换器、队列和唯一业务绑定。
     *
     * @param runtime 当前运行环境
     * @param admin 声明这些拓扑的唯一管理器
     * @return 由官方管理器在连接创建后处理的真实拓扑
     */
    @Bean
    public Declarables alertTopology(RuntimeProperties runtime, @Qualifier("alertRabbitAdmin") RabbitAdmin admin) {
        String name = "lisops." + runtime.environment() + ".alerts";
        var exchange = new DirectExchange(name, true, false);
        var queue = new Queue(name, true, false, false);
        var binding = new Binding(name, Binding.DestinationType.QUEUE, name, "alert", java.util.Map.of());
        exchange.setAdminsThatShouldDeclare(admin);
        queue.setAdminsThatShouldDeclare(admin);
        binding.setAdminsThatShouldDeclare(admin);
        return new Declarables(exchange, queue, binding);
    }
}
