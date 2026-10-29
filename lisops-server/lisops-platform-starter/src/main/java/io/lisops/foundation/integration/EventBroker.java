package io.lisops.foundation.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.Delivery;
import io.lisops.foundation.config.RuntimeProperties;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 维护基础消息发布确认、死信拓扑和幂等数据库消费，集中协调消费者恢复。 */
@Component
public class EventBroker {
    /**
     * 基础消息事件，eventId 用于发布标识和数据库幂等去重。
     *
     * @param eventId 同时用于消息属性和数据库幂等判断的事件标识
     * @param payload 基础事件文本载荷，UTF-8 长度最多 8192 字节
     */
    public record FoundationEvent(String eventId, String payload) {}
    private final ConnectionFactory factory;
    private final ObjectMapper json;
    private final String topology;
    private final long timeoutMs;
    private Connection connection;
    private volatile Channel consumer;
    private volatile boolean consumerRegistered;
    private String consumerTag;

    /**
     * 绑定当前环境消息拓扑、严格 JSON 编码及外部配置的连接工厂。
     *
     * @param runtime 当前服务角色、实例和运行边界配置
     * @param dependencies 外部依赖地址、身份及有界超时配置
     * @param json 项目使用的 JSON 编码器；严格边界按需复制配置
     */
    @Autowired
    public EventBroker(RuntimeProperties runtime, DependencyProperties dependencies, ObjectMapper json) {
        this("lisops." + runtime.environment() + ".foundation", dependencies.broker().timeout().toMillis(),
                json, configuredFactory(dependencies.broker()));
    }

    /**
     * 绑定当前环境消息拓扑、严格 JSON 编码及外部配置的连接工厂。
     *
     * @param topology 按项目和运行环境隔离的消息交换机与队列名称前缀
     * @param timeoutMs 消息发布确认及连接中止操作的最长毫秒数
     * @param json 项目使用的 JSON 编码器；严格边界按需复制配置
     * @param factory 已配置外部消息身份及超时的连接工厂
     */
    EventBroker(String topology, long timeoutMs, ObjectMapper json, ConnectionFactory factory) {
        this.topology = topology;
        this.timeoutMs = timeoutMs;
        this.json = json.copy().deactivateDefaultTyping().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.factory = factory;
    }

    /**
     * 配置消息连接身份、期限和连接恢复；拓扑及消费者登记由应用调度器负责。
     *
     * @param configuration 消息连接地址、身份、虚拟主机与期限
     * @return 配置外部消息身份、操作期限和连接恢复、禁用拓扑自动恢复的连接工厂
     */
    private static ConnectionFactory configuredFactory(DependencyProperties.Broker configuration) {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(configuration.host()); factory.setPort(configuration.port());
        factory.setUsername(configuration.username()); factory.setPassword(configuration.password());
        factory.setVirtualHost(configuration.vhost());
        int timeout = Math.toIntExact(configuration.timeout().toMillis());
        factory.setConnectionTimeout(timeout); factory.setHandshakeTimeout(timeout);
        factory.setChannelRpcTimeout(timeout); factory.setRequestedHeartbeat(5);
        factory.setAutomaticRecoveryEnabled(true); factory.setNetworkRecoveryInterval(2000);
        // 消费登记由单一调度器负责，关闭自动拓扑恢复以免重复登记。
        factory.setTopologyRecoveryEnabled(false);
        return factory;
    }

    /**
     * 延迟创建共享连接；处于恢复中的关闭连接按不可用处理。
     *
     * @return 当前打开的共享消息连接；尚未创建时会延迟创建，恢复中不返回关闭连接
     * @throws IOException 连接建立失败或现有连接尚处于恢复状态
     * @throws TimeoutException 在限定期限内无法建立消息连接或完成通道操作
     */
    private synchronized Connection connection() throws IOException, TimeoutException {
        if (connection == null) connection = factory.newConnection("lisops-foundation");
        if (!connection.isOpen()) throw new IOException("MQ_RECOVERING");
        return connection;
    }

    /**
     * 幂等声明持久交换机、主队列和不可重入的死信路由。
     *
     * @param channel 本次消息操作使用的 RabbitMQ 通道
     * @throws IOException 网络、请求正文或受控资源读取失败
     */
    private void declare(Channel channel) throws IOException {
        channel.exchangeDeclare(topology, "direct", true);
        channel.exchangeDeclare(topology + ".dead", "direct", true);
        channel.queueDeclare(topology + ".dead", true, false, false, Map.of());
        channel.queueBind(topology + ".dead", topology + ".dead", "invalid");
        channel.queueDeclare(topology, true, false, false,
                Map.of("x-dead-letter-exchange", topology + ".dead", "x-dead-letter-routing-key", "invalid"));
        channel.queueBind(topology, topology, "event");
    }

    /**
     * 验证事件契约后序列化并进入带确认的发布路径。
     *
     * @param event 含幂等事件标识及受限正文的基础消息
     * @throws IOException 网络、请求正文或受控资源读取失败
     * @throws TimeoutException 在限定期限内无法建立消息连接或完成通道操作
     * @throws InterruptedException 消息发布确认等待或已声明的同步操作被中断
     */
    public void publish(FoundationEvent event) throws IOException, TimeoutException, InterruptedException {
        validate(event);
        publishBytes(event.eventId(), json.writeValueAsBytes(event));
    }

    /**
     * 限制消息标识和字节数，以持久化及 mandatory 发布，并等待服务端确认。
     *
     * @param eventId 同时用于消息属性和数据库幂等判断的事件标识
     * @param content 最多 65536 字节的消息正文，基础测试可显式使用非法 JSON
     * @throws IOException 连接处于恢复、发布无确认或消息不可路由，以及通道操作失败
     * @throws TimeoutException 在限定期限内无法建立消息连接或完成通道操作
     * @throws InterruptedException 消息发布确认等待或已声明的同步操作被中断
     * @throws IllegalArgumentException 事件标识、空正文或消息大小不符合基础发布约束
     */
    public void publishBytes(String eventId, byte[] content) throws IOException, TimeoutException, InterruptedException {
        if (eventId == null || !eventId.matches("[A-Za-z0-9_.-]{1,128}") || content == null || content.length > 65536)
            throw new IllegalArgumentException("foundation event invalid");
        try (Channel publisher = connection().createChannel()) {
            declare(publisher);
            publisher.confirmSelect();
            AtomicBoolean returned = new AtomicBoolean();
            publisher.addReturnListener(envelope -> returned.set(true));
            var properties = new AMQP.BasicProperties.Builder().deliveryMode(2).contentType("application/json")
                    .messageId(eventId).build();
            publisher.basicPublish(topology, "event", true, properties, content);
            if (!publisher.waitForConfirms(timeoutMs) || returned.get()) throw new IOException("MQ_PUBLISH_REJECTED");
        }
    }

    /**
     * 确保只有一个有效消费者登记，失效登记先清理，再声明拓扑并手动确认消费。
     *
     * @param database 访问当前 schema 的参数化运行账号 JDBC 组件
     * @throws IOException 网络、请求正文或受控资源读取失败
     * @throws TimeoutException 在限定期限内无法建立消息连接或完成通道操作
     */
    public synchronized void consume(JdbcTemplate database) throws IOException, TimeoutException {
        if (consumerAvailable()) return;
        clearRegistration();
        Channel channel = consumerChannel();
        declare(channel);
        channel.basicQos(10);
        consumerTag = channel.basicConsume(topology, false,
                (tag, delivery) -> accept(database, channel, delivery), tag -> cancelled(channel, tag));
        consumerRegistered = true;
    }

    /**
     * 复用可用消费通道，重建时注册关闭回调使状态及时失效。
     *
     * @return 可用且带状态失效监听器的当前消费通道
     * @throws IOException 网络、请求正文或受控资源读取失败
     * @throws TimeoutException 在限定期限内无法建立消息连接或完成通道操作
     */
    private Channel consumerChannel() throws IOException, TimeoutException {
        if (consumer == null || !consumer.isOpen()) {
            Channel channel = connection().createChannel();
            consumer = channel;
            channel.addShutdownListener(signal -> channelStopped(channel));
        }
        return consumer;
    }

    /**
     * 先校验消息并按事件标识幂等落库，再确认；解析或持久化失败进入死信。
     *
     * @param database 访问当前 schema 的参数化运行账号 JDBC 组件
     * @param channel 本次消息操作使用的 RabbitMQ 通道
     * @param delivery 消息代理交付的信封、属性及正文
     * @throws IOException 网络、请求正文或受控资源读取失败
     */
    private void accept(JdbcTemplate database, Channel channel, Delivery delivery) throws IOException {
        long deliveryTag = delivery.getEnvelope().getDeliveryTag();
        try {
            FoundationEvent event = decode(delivery);
            // 先按事件标识幂等落库再 ACK；重投可以去重，失败则不能提前确认成功。
            database.update("INSERT INTO foundation_events(event_id,payload) VALUES (?,?) ON CONFLICT DO NOTHING",
                    event.eventId(), event.payload());
            channel.basicAck(deliveryTag, false);
        } catch (JsonProcessingException | IllegalArgumentException | DataAccessException rejected) {
            channel.basicReject(deliveryTag, false);
        }
    }

    /**
     * 验证消息编码、大小、正文契约及消息属性标识一致性。
     *
     * @param delivery 消息代理交付的信封、属性及正文
     * @return 正文及属性 eventId 一致且满足固定契约的基础事件
     * @throws IOException 消息正文不能按固定事件类型解析为合法 JSON
     * @throws IllegalArgumentException 消息编码、大小、正文契约或属性事件标识不一致
     */
    private FoundationEvent decode(Delivery delivery) throws IOException {
        if (delivery.getBody().length > 65536 || !"application/json".equals(delivery.getProperties().getContentType()))
            throw new IllegalArgumentException("foundation event encoding invalid");
        FoundationEvent event = json.readValue(delivery.getBody(), FoundationEvent.class);
        validate(event);
        if (!event.eventId().equals(delivery.getProperties().getMessageId()))
            throw new IllegalArgumentException("event identity mismatch");
        return event;
    }

    /**
     * 只处理当前消费者的取消回调，迟到取消事件不能清理替代登记。
     *
     * @param channel 本次消息操作使用的 RabbitMQ 通道
     * @param cancelledTag 消息代理回调中被取消的消费者标签
     */
    private synchronized void cancelled(Channel channel, String cancelledTag) {
        if (consumer == channel && cancelledTag.equals(consumerTag)) clearRegistration();
    }

    /**
     * 仅在当前消费通道关闭时撤销登记状态。
     *
     * @param channel 本次消息操作使用的 RabbitMQ 通道
     */
    private synchronized void channelStopped(Channel channel) {
        if (consumer == channel) clearRegistration();
    }

    /** 清除消费者标志和标签，供恢复及关闭流程统一使用。 */
    private void clearRegistration() {
        consumerRegistered = false;
        consumerTag = null;
    }

    /**
     * 在通道可用时主动取消消费者，并清除登记状态以允许后续恢复。
     *
     * @throws IOException 网络、请求正文或受控资源读取失败
     */
    public synchronized void cancelConsumer() throws IOException {
        if (consumerRegistered && consumer != null && consumer.isOpen()) consumer.basicCancel(consumerTag);
        clearRegistration();
    }

    /**
     * 检查共享消息连接是否可用，恢复中不报告成功。
     *
     * @return 共享连接当前打开时为 true；恢复或连接失败以异常体现
     * @throws IOException 网络、请求正文或受控资源读取失败
     * @throws TimeoutException 在限定期限内无法建立消息连接或完成通道操作
     */
    public boolean available() throws IOException, TimeoutException { return connection().isOpen(); }
    /**
     * 同时要求已登记消费者和可用通道，避免仅凭通道打开误报就绪。
     *
     * @return 已经登记且当前消费通道仍打开时为 true
     */
    public boolean consumerAvailable() {
        Channel current = consumer;
        return consumerRegistered && current != null && current.isOpen();
    }

    /**
     * 通过独立短期通道读取死信队列积压数量。
     *
     * @return 当前环境基础死信队列的消息数量，可为零
     * @throws IOException 网络、请求正文或受控资源读取失败
     * @throws TimeoutException 在限定期限内无法建立消息连接或完成通道操作
     */
    public long deadMessages() throws IOException, TimeoutException {
        try (Channel probe = connection().createChannel()) {
            declare(probe);
            return probe.messageCount(topology + ".dead");
        }
    }

    /**
     * 校验受支持事件标识和载荷字节上限。
     *
     * @param event 含幂等事件标识及受限正文的基础消息
     * @throws IllegalArgumentException 事件、标识或受限载荷不符合基础消息契约
     */
    private static void validate(FoundationEvent event) {
        if (event == null || event.eventId() == null || !event.eventId().matches("[A-Za-z0-9_.-]{1,128}")
                || event.payload() == null || event.payload().getBytes(StandardCharsets.UTF_8).length > 8192)
            throw new IllegalArgumentException("foundation event invalid");
    }

    /** 清除消费者状态并限时中止连接，即使连接正在恢复也必须停止资源恢复。 */
    @PreDestroy public synchronized void close() {
        clearRegistration();
        if (connection != null) connection.abort(Math.toIntExact(timeoutMs));
    }
}
