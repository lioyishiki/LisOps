package io.lisops.controlplane.alerts.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.repository.AlertNotificationRepository;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.config.RetryInterceptorBuilder;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.amqp.rabbit.retry.ImmediateRequeueMessageRecoverer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 使用官方推送监听容器，在 inbox 与通知或持久重试意图提交后才手动确认消息。 */
@Component
public class AlertNotificationConsumer {
    private static final Logger LOG = LoggerFactory.getLogger(AlertNotificationConsumer.class);
    private final AlertNotificationRepository repository;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    private final SimpleMessageListenerContainer consumer;

    /**
     * 绑定真实数据库事务与共享 AMQP 连接，不在业务类自行创建原生连接。
     *
     * @param broker 当前环境的消息队列边界
     * @param repository 通知与重试的真实 MyBatis 仓储
     * @param json 消息 JSON 解析器
     * @param manager 数据库事务管理器
     * @param factory Spring 管理的共享消息连接工厂
     */
    @Autowired
    public AlertNotificationConsumer(AlertBroker broker, AlertNotificationRepository repository, ObjectMapper json,
            PlatformTransactionManager manager, ConnectionFactory factory) {
        this(broker, repository, json, manager, new SimpleMessageListenerContainer(factory));
    }

    /**
     * 设置有界在途消息、手动确认、容器恢复和数据库不可用时的标准退避。
     *
     * @param broker 当前环境的固定消息队列
     * @param repository 通知和持久重试仓储
     * @param json 消息解析器
     * @param manager 数据库事务管理器
     * @param consumer 官方监听容器，可由测试替换
     */
    AlertNotificationConsumer(AlertBroker broker, AlertNotificationRepository repository, ObjectMapper json,
            PlatformTransactionManager manager, SimpleMessageListenerContainer consumer) {
        this.repository = repository;
        this.json = json;
        this.transactions = new TransactionTemplate(manager);
        this.consumer = consumer;
        consumer.setQueueNames(broker.queue());
        consumer.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        consumer.setPrefetchCount(16);
        consumer.setConcurrentConsumers(1);
        consumer.setAutoStartup(false);
        consumer.setRecoveryInterval(2000);
        consumer.setShutdownTimeout(2000);
        consumer.setConsumerStartTimeout(2000);
        consumer.setMissingQueuesFatal(false);
        // 持久意图无法写入时仍保留投递；每轮至少退避一秒，避免数据库故障造成热重排队。
        consumer.setAdviceChain(RetryInterceptorBuilder.stateless().maxAttempts(2)
                .backOffOptions(1000, 1, 1000).recoverer(new ImmediateRequeueMessageRecoverer()).build());
        consumer.setMessageListener((ChannelAwareMessageListener) this::accept);
    }

    /** 首次调度启动官方容器，后续重连和重新消费由容器管理。 */
    @Scheduled(fixedDelay = 1000)
    public synchronized void consume() {
        if (consumer.isRunning()) return;
        try { consumer.start(); }
        catch (AmqpException unavailable) { LOG.warn("alert consumer unavailable"); }
    }

    /**
     * 通过权威事件重读生成通知，只有业务或重试意图提交成功后才 ACK。
     *
     * @param message 官方容器交付的原始消息
     * @param channel 当前手动确认通道
     * @throws IOException 解析或消息确认失败
     * @throws DataAccessException 业务事务与持久重试意图都无法提交
     */
    private void accept(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        EntityId eventId;
        try { eventId = eventId(message); }
        catch (IllegalArgumentException | JsonProcessingException malformed) {
            channel.basicReject(tag, false);
            LOG.warn("alert invalid message rejected");
            return;
        }
        try {
            transactions.executeWithoutResult(status -> {
                if (!repository.hasFailure(eventId)) notifyEvent(eventId);
            });
        } catch (DataAccessException failure) {
            // 第一事务已经回滚；只有独立事务保存了失败意图，才可消费本次 Broker 投递。
            transactions.executeWithoutResult(status -> repository.defer(eventId));
        }
        channel.basicAck(tag, false);
    }

    /** 每轮最多租用十六个到期事件，业务失败次数和下次重试时刻全部持久化。 */
    @Scheduled(fixedDelay = 1000)
    public void retry() {
        try {
            for (int count = 0; count < 16; count++) {
                EntityId eventId = transactions.execute(status -> repository.claimRetry());
                if (eventId == null) break;
                try {
                    transactions.executeWithoutResult(status -> {
                        notifyEvent(eventId);
                        repository.deleteFailure(eventId);
                    });
                } catch (DataAccessException failure) {
                    transactions.executeWithoutResult(status -> repository.retryFailed(eventId));
                }
            }
        } catch (DataAccessException unavailable) { LOG.warn("alert retry database unavailable"); }
    }

    /**
     * 在调用方同一事务内写 inbox 和实时授权接收者的通知。
     *
     * @param eventId 稳定权威事件标识
     */
    private void notifyEvent(EntityId eventId) { repository.notifyEvent(eventId); }

    /**
     * 验证正文上限、事件身份和消息属性，不信任消息自报的用户或主机。
     *
     * @param message 官方容器提供的消息
     * @return 通过数据库权威核验的事件标识
     * @throws IOException JSON 解析失败
     * @throws IllegalArgumentException 大小、类型或事件身份不合法
     * @throws DataAccessException 权威数据库不可用
     */
    private EntityId eventId(Message message) throws IOException {
        var properties = message.getMessageProperties();
        if (message.getBody().length > 8192 || !"application/json".equals(properties.getContentType()))
            throw new IllegalArgumentException("Alert message invalid");
        var payload = json.readTree(message.getBody());
        var eventIdentity = payload.path("eventId");
        if (!eventIdentity.isTextual()) throw new IllegalArgumentException("Alert event identity invalid");
        EntityId id = EntityId.parse(eventIdentity.textValue());
        if (!id.toString().equals(properties.getMessageId())) throw new IllegalArgumentException("Alert message identity invalid");
        if (repository.countEvent(id) != 1) throw new IllegalArgumentException("Alert event not authoritative");
        return id;
    }

    /** 销毁自身监听容器，数据库与共享消息连接仍由各自 Spring Bean 负责。 */
    @PreDestroy public synchronized void close() { consumer.destroy(); }
}
