package io.lisops.foundation.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import io.lisops.foundation.config.RuntimeProperties;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 使用 Spring AMQP 模板和监听容器管理发布、恢复及消费，保留事件幂等合同。 */
@Component
public class EventBroker {
    /**
     * 基础事件标识与受限文本载荷；标识用于数据库逻辑去重。
     * @param eventId 稳定幂等事件标识
     * @param payload 不超过 8192 字节的文本载荷
     */
    public record FoundationEvent(String eventId, String payload) {}
    /**
     * 当前环境拓扑及单次发布确认期限，不包含依赖秘密。
     * @param topology 环境隔离的固定拓扑名称
     * @param timeoutMs 单次确认和容器关闭的毫秒期限
     */
    record Settings(String topology, long timeoutMs) {}
    private final Settings settings;
    private final ObjectMapper json;
    private final RabbitTemplate template;
    private final RabbitAdmin admin;
    private final SimpleMessageListenerContainer consumer;

    /**
     * 注入唯一官方模板，消息工厂的资源所有权留在 Spring 容器。
     * @param runtime 当前环境身份
     * @param dependencies 消息期限配置
     * @param json 标准 JSON 映射器
     * @param template 管理连接与确认的官方模板
     */
    @Autowired
    public EventBroker(RuntimeProperties runtime, DependencyProperties dependencies, ObjectMapper json, RabbitTemplate template) {
        this(new Settings("lisops." + runtime.environment() + ".foundation", dependencies.broker().timeout().toMillis()),
                json, template, new SimpleMessageListenerContainer(template.getConnectionFactory()));
    }

    /**
     * 允许测试替换官方容器边界，生产不维护第二套消费注册状态机。
     * @param settings 固定拓扑和有界期限
     * @param json 不启用多态类型的标准 JSON 映射器
     * @param template 官方消息模板
     * @param consumer 当前组件拥有的官方监听容器
     */
    EventBroker(Settings settings, ObjectMapper json, RabbitTemplate template, SimpleMessageListenerContainer consumer) {
        this.settings = settings;
        this.json = json.copy().deactivateDefaultTyping().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.template = template;
        this.admin = new RabbitAdmin(template.getConnectionFactory());
        this.consumer = consumer;
        consumer.setQueueNames(settings.topology());
        consumer.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        consumer.setPrefetchCount(10);
        consumer.setConcurrentConsumers(1);
        consumer.setAutoStartup(false);
        consumer.setRecoveryInterval(2000);
        consumer.setShutdownTimeout(settings.timeoutMs());
        consumer.setConsumerStartTimeout(settings.timeoutMs());
        consumer.setMissingQueuesFatal(false);
    }

    /** 幂等声明固定主队列与不可重入死信路由，不依赖自写通道恢复。 */
    private void declare() {
        String topology = settings.topology();
        admin.declareExchange(new DirectExchange(topology, true, false));
        admin.declareExchange(new DirectExchange(topology + ".dead", true, false));
        admin.declareQueue(new Queue(topology + ".dead", true, false, false));
        admin.declareBinding(new Binding(topology + ".dead", Binding.DestinationType.QUEUE, topology + ".dead", "invalid", Map.of()));
        admin.declareQueue(new Queue(topology, true, false, false,
                Map.of("x-dead-letter-exchange", topology + ".dead", "x-dead-letter-routing-key", "invalid")));
        admin.declareBinding(new Binding(topology, Binding.DestinationType.QUEUE, topology, "event", Map.of()));
    }

    /**
     * 验证基础事件后交给官方模板发布，不自动重试业务提交。
     * @param event 受限基础事件
     * @throws IOException 编码、连接或联合确认失败
     * @throws TimeoutException 期限内未收到 Broker 确认
     * @throws InterruptedException 等待确认被中断
     */
    public void publish(FoundationEvent event) throws IOException, TimeoutException, InterruptedException {
        validate(event);
        publishBytes(event.eventId(), json.writeValueAsBytes(event));
    }

    /**
     * 通过标准关联 future 联合裁决 mandatory return 与 confirm，禁止只凭 ACK 成功。
     * @param eventId 固定事件标识
     * @param content 最多 65536 字节的编码正文
     * @throws IOException 连接、发送或联合确认失败
     * @throws TimeoutException 期限内没有完成确认
     * @throws InterruptedException 等待确认被中断
     * @throws IllegalArgumentException 标识或正文不符合边界
     */
    public void publishBytes(String eventId, byte[] content) throws IOException, TimeoutException, InterruptedException {
        if (eventId == null || !eventId.matches("[A-Za-z0-9_.-]{1,128}") || content == null || content.length > 65536)
            throw new IllegalArgumentException("foundation event invalid");
        try {
            declare();
            var properties = new MessageProperties();
            properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            properties.setContentType("application/json");
            properties.setMessageId(eventId);
            var correlation = new CorrelationData(java.util.UUID.randomUUID().toString());
            template.send(settings.topology(), "event", new Message(content, properties), correlation);
            var confirmation = correlation.getFuture().get(settings.timeoutMs(), TimeUnit.MILLISECONDS);
            if (!confirmation.isAck() || correlation.getReturned() != null) throw new IOException("MQ_PUBLISH_REJECTED");
        } catch (AmqpException | ExecutionException unavailable) { throw new IOException("MQ_PUBLISH_UNAVAILABLE", unavailable); }
    }

    /**
     * 仅启动一个官方监听容器；取消、连接失效和再登记由容器管理。
     * @param database 与幂等事件落库共享的运行数据库
     * @throws IOException 消费声明或启动失败
     * @throws TimeoutException 保留既有调用方的消息期限异常合同
     */
    public synchronized void consume(JdbcTemplate database) throws IOException, TimeoutException {
        if (consumer.isRunning()) return;
        try {
            declare();
            consumer.setMessageListener((ChannelAwareMessageListener) (message, channel) -> accept(database, channel, message));
            consumer.start();
        } catch (AmqpException unavailable) { throw new IOException("MQ_CONSUMER_UNAVAILABLE", unavailable); }
    }

    /**
     * 先按稳定事件标识提交数据库再 ACK；坏消息或数据库失败仍按原合同进入死信。
     * @param database 事件幂等落库入口
     * @param channel 当前手动确认通道
     * @param message 官方容器交付的有界消息
     * @throws IOException 消息读取、ACK 或拒绝失败
     */
    private void accept(JdbcTemplate database, Channel channel, Message message) throws IOException {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();
        try {
            FoundationEvent event = decode(message);
            database.update("INSERT INTO foundation_events(event_id,payload) VALUES (?,?) ON CONFLICT DO NOTHING",
                    event.eventId(), event.payload());
            channel.basicAck(deliveryTag, false);
        } catch (JsonProcessingException | IllegalArgumentException | DataAccessException rejected) {
            channel.basicReject(deliveryTag, false);
        }
    }

    /**
     * 校验传输编码、受限正文与消息属性中的同一事件身份。
     * @param message 原始消息正文及属性
     * @return 已核验身份与大小的基础事件
     * @throws IOException JSON 编码错误
     * @throws IllegalArgumentException 编码类型、事件字段或消息身份非法
     */
    private FoundationEvent decode(Message message) throws IOException {
        if (message.getBody().length > 65536 || !"application/json".equals(message.getMessageProperties().getContentType()))
            throw new IllegalArgumentException("foundation event encoding invalid");
        FoundationEvent event = json.readValue(message.getBody(), FoundationEvent.class);
        validate(event);
        if (!event.eventId().equals(message.getMessageProperties().getMessageId()))
            throw new IllegalArgumentException("event identity mismatch");
        return event;
    }

    /**
     * 主动停止官方消费者；后续调度可恢复，不能关闭进程共享工厂。
     * @throws IOException 保留既有调用方的停止异常合同
     */
    public synchronized void cancelConsumer() throws IOException { consumer.stop(); }

    /**
     * 通过官方模板短期借用通道探测连接，失败不能沿用旧成功状态。
     * @return 当前通道真实打开时为 true
     * @throws IOException 无法获得可用连接
     * @throws TimeoutException 保留既有调用方的探测期限异常合同
     */
    public boolean available() throws IOException, TimeoutException {
        try { return Boolean.TRUE.equals(template.execute(Channel::isOpen)); }
        catch (AmqpException unavailable) { throw new IOException("MQ_UNAVAILABLE", unavailable); }
    }

    /**
     * 同时核验容器运行与实际活动消费者数。
     * @return 官方容器运行且至少存在一个活动消费者时为 true
     */
    public boolean consumerAvailable() { return consumer.isRunning() && consumer.getActiveConsumerCount() > 0; }

    /**
     * 通过官方管理器读取固定死信队列数量。
     * @return 当前死信队列中的可用消息数量
     * @throws IOException 队列声明、查询或连接失败
     * @throws TimeoutException 保留既有调用方的查询期限异常合同
     */
    public long deadMessages() throws IOException, TimeoutException {
        try {
            declare();
            var properties = admin.getQueueProperties(settings.topology() + ".dead");
            if (properties == null) throw new IOException("MQ_QUEUE_UNAVAILABLE");
            return ((Number) properties.get(RabbitAdmin.QUEUE_MESSAGE_COUNT)).longValue();
        } catch (AmqpException unavailable) { throw new IOException("MQ_UNAVAILABLE", unavailable); }
    }

    /**
     * 校验业务事件身份与最多 8192 字节文本载荷。
     * @param event 需要发布或消费的基础事件
     * @throws IllegalArgumentException 事件为空、标识不合法或文本超过预算
     */
    private static void validate(FoundationEvent event) {
        if (event == null || event.eventId() == null || !event.eventId().matches("[A-Za-z0-9_.-]{1,128}")
                || event.payload() == null || event.payload().getBytes(StandardCharsets.UTF_8).length > 8192)
            throw new IllegalArgumentException("foundation event invalid");
    }

    /** 销毁自身监听容器；共享模板与连接工厂由各自 Spring Bean 销毁。 */
    @PreDestroy public synchronized void close() { consumer.destroy(); }
}
