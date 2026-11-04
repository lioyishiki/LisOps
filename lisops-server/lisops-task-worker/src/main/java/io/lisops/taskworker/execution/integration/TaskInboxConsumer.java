package io.lisops.taskworker.execution.integration;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskTransportTypes.ClaimRequest;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.taskworker.execution.repository.TaskInboxRepository;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 官方 AMQP 消费容器：先提交持久收件箱再手动确认，有限重试后保留死信。 */
@Component
public final class TaskInboxConsumer {
    private final TaskInboxRepository inbox;
    private final RabbitAdmin admin;
    private final SimpleMessageListenerContainer container;
    private final MeterRegistry metrics;
    private final String topology;
    private final ObjectMapper json = new ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** 装配官方重试与手动确认，不自建通道恢复循环。 @param connections 官方共享连接工厂 @param inbox 持久收件箱 @param runtime 环境隔离配置 @param metrics 指标出口 */
    public TaskInboxConsumer(ConnectionFactory connections, TaskInboxRepository inbox, RuntimeProperties runtime, MeterRegistry metrics) {
        this.inbox = inbox; this.metrics = metrics;
        topology = "lisops." + runtime.environment() + ".tasks";
        admin = new RabbitAdmin(connections);
        container = new SimpleMessageListenerContainer(connections);
        container.setQueueNames(topology); container.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        container.setPrefetchCount(10); container.setConcurrentConsumers(1); container.setAutoStartup(false);
        container.setDefaultRequeueRejected(false); container.setMissingQueuesFatal(false); container.setRecoveryInterval(2000);
        container.setShutdownTimeout(3000);
        container.setAdviceChain(RetryInterceptorBuilder.stateless().maxAttempts(3).backOffOptions(200, 2, 1000)
                .recoverer((message, failure) -> {
                    metrics.counter("lisops.task.consumer.dead.letters").increment();
                    // 官方默认recoverer会记录原Message；固定原因避免毒消息正文进入日志。
                    throw new AmqpRejectAndDontRequeueException("TASK_INBOX_RETRY_EXHAUSTED", true, failure);
                }).build());
        container.setMessageListener((ChannelAwareMessageListener) this::accept);
    }

    /** 持久事务返回后才确认；异常原样交给官方有限重试。 @param message 受控消息 @param channel 当前手动确认通道 @throws IOException 通道确认失败 */
    void accept(Message message, com.rabbitmq.client.Channel channel) throws IOException {
        inbox.receive(decode(message));
        // receive 返回即代表 PG 已提交；连接此时断开只会重复同一个收件箱事件。
        channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
    }

    /** 幂等声明固定拓扑，连接恢复交给 Spring；声明失败保留不可用指标并等待下次。 */
    @Scheduled(fixedDelayString = "${lisops.tasks.consumer-recovery-ms:2000}")
    public synchronized void ensureStarted() {
        if (container.isRunning()) return;
        try {
            admin.declareExchange(new DirectExchange(topology, true, false));
            admin.declareExchange(new DirectExchange(topology + ".dead", true, false));
            admin.declareQueue(new Queue(topology + ".dead", true, false, false));
            admin.declareBinding(new Binding(topology + ".dead", Binding.DestinationType.QUEUE, topology + ".dead", "invalid", Map.of()));
            admin.declareQueue(new Queue(topology, true, false, false,
                    Map.of("x-dead-letter-exchange", topology + ".dead", "x-dead-letter-routing-key", "invalid")));
            admin.declareBinding(new Binding(topology, Binding.DestinationType.QUEUE, topology, "execute", Map.of()));
            container.start();
        } catch (AmqpException unavailable) { metrics.counter("lisops.task.consumer.unavailable").increment(); }
    }

    /** 严格解码三字段幂等事件，毒消息不能进入任务领取。 @param message AMQP 原始消息 @return 已验证的事件 */
    ClaimRequest decode(Message message) {
        try {
            if (message.getBody().length > 8192 || !"application/json".equals(message.getMessageProperties().getContentType())) throw invalid();
            JsonNode event = json.readTree(message.getBody());
            if (event == null || !event.isObject() || event.size() != 3) throw invalid();
            for (String key : Set.of("eventId", "taskId", "recoveryGeneration")) if (!event.path(key).isTextual()) throw invalid();
            ClaimRequest request = new ClaimRequest(EntityId.parse(event.path("eventId").asText()), EntityId.parse(event.path("taskId").asText()),
                    event.path("recoveryGeneration").asText());
            if (!request.recoveryGeneration().matches("[A-Za-z0-9_-]{43}")
                    || !request.eventId().toString().equals(message.getMessageProperties().getMessageId())) throw invalid();
            return request;
        } catch (IOException | IllegalArgumentException malformed) { throw invalid(); }
    }

    /** 产生固定拒绝原因并由官方容器送往死信。 @return 禁止重新入队的异常 */
    private static AmqpRejectAndDontRequeueException invalid() { return new AmqpRejectAndDontRequeueException("INVALID_TASK_EVENT"); }
    /** 停止自身容器，不关闭其他业务共享的连接工厂。 */
    @PreDestroy public synchronized void close() { container.destroy(); }
}
