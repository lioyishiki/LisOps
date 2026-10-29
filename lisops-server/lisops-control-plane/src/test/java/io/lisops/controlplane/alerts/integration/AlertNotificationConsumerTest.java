package io.lisops.controlplane.alerts.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.repository.AlertNotificationRepository;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 验证业务提交、持久失败意图和手动消息确认的先后关系。 */
class AlertNotificationConsumerTest {
    private final EntityId id = nextId();
    private final AlertNotificationRepository repository = mock(AlertNotificationRepository.class);
    private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    private final SimpleMessageListenerContainer container = mock(SimpleMessageListenerContainer.class);
    private final Channel channel = mock(Channel.class);
    private AlertNotificationConsumer consumer;
    private ChannelAwareMessageListener listener;

    /** 只替换官方容器和真实仓储边界，不伪造消息投递线程。 */
    @BeforeEach void setUp() {
        var broker = mock(AlertBroker.class);
        when(broker.queue()).thenReturn("lisops.test.alerts");
        when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        when(repository.countEvent(id)).thenReturn(1L);
        consumer = new AlertNotificationConsumer(broker, repository, new ObjectMapper().registerModule(new io.lisops.foundation.http.EntityIdJsonModule()), manager, container);
        var capture = ArgumentCaptor.forClass(org.springframework.amqp.core.MessageListener.class);
        verify(container).setMessageListener(capture.capture());
        listener = (ChannelAwareMessageListener) capture.getValue();
    }

    /**
     * 消费成功必须先提交通知事务，再确认该次消息。
     *
     * @throws Exception 调用监听器或校验 AMQP 确认、拒绝操作失败
     */
    @Test void successfulTransactionCommitsBeforeAck() throws Exception {
        listener.onMessage(message(), channel);
        var order = inOrder(repository, manager, channel);
        order.verify(repository).notifyEvent(id);
        order.verify(manager).commit(any());
        order.verify(channel).basicAck(7, false);
    }

    /**
     * 业务回滚后只有独立持久失败意图提交才可以 ACK。
     *
     * @throws Exception 调用监听器或校验 AMQP 确认、拒绝操作失败
     */
    @Test void failedBusinessMustPersistRetryBeforeAck() throws Exception {
        doThrow(new DataAccessResourceFailureException("synthetic unavailable")).when(repository).notifyEvent(id);
        listener.onMessage(message(), channel);
        var order = inOrder(repository, manager, channel);
        order.verify(manager).rollback(any());
        order.verify(repository).defer(id);
        order.verify(manager).commit(any());
        order.verify(channel).basicAck(7, false);
    }

    /**
     * 数据库无法保存重试意图时不能丢弃 Broker 中尚未确认的投递。
     *
     * @throws Exception 调用监听器或校验 AMQP 确认、拒绝操作失败
     */
    @Test void failedRetryPersistenceNeverAcknowledges() throws Exception {
        doThrow(new DataAccessResourceFailureException("synthetic unavailable")).when(repository).notifyEvent(id);
        doThrow(new DataAccessResourceFailureException("synthetic unavailable")).when(repository).defer(id);
        assertThatThrownBy(() -> listener.onMessage(message(), channel)).isInstanceOf(DataAccessResourceFailureException.class);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        verify(channel, never()).basicReject(anyLong(), anyBoolean());
    }

    /**
     * 已有持久失败意图的重投不绕过数据库重试预算。
     *
     * @throws Exception 调用监听器或校验 AMQP 确认、拒绝操作失败
     */
    @Test void existingFailureSkipsNewBusinessAttempt() throws Exception {
        when(repository.hasFailure(id)).thenReturn(true);
        listener.onMessage(message(), channel);
        verify(repository, never()).notifyEvent(any());
        verify(channel).basicAck(7, false);
    }

    /**
     * 身份属性不一致的消息直接拒绝且不重入队列。
     *
     * @throws Exception 调用监听器或校验 AMQP 确认、拒绝操作失败
     */
    @Test void malformedIdentityIsRejectedWithoutBusinessWrite() throws Exception {
        var message = message();
        message.getMessageProperties().setMessageId("synthetic-wrong-id");
        listener.onMessage(message, channel);
        verify(channel).basicReject(7, false);
        verify(repository, never()).notifyEvent(any());
        verify(manager, never()).commit(any());
    }

    /**
     * 消息正文的实体身份必须为十进制字符串，JSON 数字不能绕过字符串精度合同。
     *
     * @throws Exception 调用监听器或校验 AMQP 确认、拒绝操作失败
     */
    @Test void numericEventIdentityIsRejectedBeforeAuthorityLookup() throws Exception {
        var properties=message().getMessageProperties();
        var numeric=new Message(("{\"eventId\":"+id+"}").getBytes(StandardCharsets.UTF_8),properties);
        listener.onMessage(numeric,channel);
        verify(channel).basicReject(7,false);
        verify(repository,never()).countEvent(any());
        verify(repository,never()).notifyEvent(any());
    }

    /** 到期重试仍受每轮十六个事件的预算约束。 */
    @Test void retryIsBoundedAndDeletesOnlyAfterBusiness() {
        when(repository.claimRetry()).thenReturn(id);
        consumer.retry();
        verify(repository, times(16)).claimRetry();
        verify(repository, times(16)).notifyEvent(id);
        verify(repository, times(16)).deleteFailure(id);
        var order = inOrder(repository);
        order.verify(repository).notifyEvent(id);
        order.verify(repository).deleteFailure(id);
    }

    /** 重复调度不创建第二个消费者，退出只销毁自己拥有的容器。 */
    @Test void officialContainerOwnsRegistrationAndShutdown() {
        consumer.consume();
        when(container.isRunning()).thenReturn(true);
        consumer.consume();
        verify(container, times(1)).start();
        consumer.close();
        verify(container).destroy();
    }

    /**
     * 创建携带同一事件身份的合成 JSON 消息。
     *
     * @return 有界正文及固定投递标签
     */
    private Message message() {
        var properties = new MessageProperties();
        properties.setContentType("application/json");
        properties.setMessageId(id.toString());
        properties.setDeliveryTag(7);
        return new Message(("{\"eventId\":\"" + id + "\"}").getBytes(StandardCharsets.UTF_8), properties);
    }
}
