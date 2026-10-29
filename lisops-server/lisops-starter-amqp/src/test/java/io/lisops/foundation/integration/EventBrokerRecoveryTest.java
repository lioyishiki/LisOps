package io.lisops.foundation.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.Connection;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

/** 验证业务依赖官方监听生命周期，以及落库与确认的顺序。 */
class EventBrokerRecoveryTest {
    private EventBroker broker;
    private SimpleMessageListenerContainer consumer;
    private Channel channel;
    private JdbcTemplate database;

    /**
     * 装配可控的官方容器、通道和数据库替身，将恢复与确认顺序隔离为确定性测试。
     *
     * @throws Exception 声明合成队列或配置通道替身失败
     */
    @BeforeEach void configure() throws Exception {
        ConnectionFactory factory = mock(ConnectionFactory.class);
        Connection connection = mock(Connection.class);
        channel = mock(Channel.class);
        database = mock(JdbcTemplate.class);
        consumer = mock(SimpleMessageListenerContainer.class);
        when(factory.createConnection()).thenReturn(connection);
        when(connection.createChannel(anyBoolean())).thenReturn(channel);
        when(connection.isOpen()).thenReturn(true);
        when(channel.isOpen()).thenReturn(true);
        when(channel.queueDeclare(anyString(), anyBoolean(), anyBoolean(), anyBoolean(), anyMap()))
                .thenReturn(mock(com.rabbitmq.client.AMQP.Queue.DeclareOk.class));
        broker = new EventBroker(new EventBroker.Settings("lisops.test.foundation", 500), new ObjectMapper(),
                new RabbitTemplate(factory), consumer);
    }

    /**
     * 验证已有活跃消费者时重复调度不会再次启动容器或重复注册消费。
     *
     * @throws Exception 调用消费注册、监听器或校验 AMQP 通道替身失败
     */
    @Test void registeredOpenChannelIsNotRegisteredTwice() throws Exception {
        broker.consume(database);
        when(consumer.isRunning()).thenReturn(true);
        when(consumer.getActiveConsumerCount()).thenReturn(1);
        broker.consume(database);
        assertThat(broker.consumerAvailable()).isTrue();
        verify(consumer, times(1)).start();
    }

    /**
     * 验证显式取消后由官方容器重新注册消费，不保留失效的活跃状态。
     *
     * @throws Exception 调用消费注册、监听器或校验 AMQP 通道替身失败
     */
    @Test void cancelledConsumerIsReregisteredByOfficialContainer() throws Exception {
        broker.consume(database);
        broker.cancelConsumer();
        verify(consumer).stop();
        when(consumer.isRunning()).thenReturn(false);
        broker.consume(database);
        verify(consumer, times(2)).start();
    }

    /**
     * 验证容器运行标志不足以报告就绪，必须同时存在活跃消费者。
     *
     * @throws Exception 调用消费注册、监听器或校验 AMQP 通道替身失败
     */
    @Test void openContainerWithoutAnActiveConsumerCannotReportReady() throws Exception {
        when(consumer.isRunning()).thenReturn(true);
        when(consumer.getActiveConsumerCount()).thenReturn(0);
        assertThat(broker.consumerAvailable()).isFalse();
        when(consumer.getActiveConsumerCount()).thenReturn(1);
        assertThat(broker.consumerAvailable()).isTrue();
    }

    /**
     * 验证取消立即清除可用状态，下一轮调度允许重新启动消费。
     *
     * @throws Exception 调用消费注册、监听器或校验 AMQP 通道替身失败
     */
    @Test void explicitCancelClearsStatusAndNextTickRegistersAgain() throws Exception {
        broker.consume(database);
        broker.cancelConsumer();
        assertThat(broker.consumerAvailable()).isFalse();
        broker.consume(database);
        verify(consumer, times(2)).start();
    }

    /**
     * 验证注册失败不能把开放通道误报为可用，后续调度仍可恢复。
     *
     * @throws Exception 调用消费注册、监听器或校验 AMQP 通道替身失败
     */
    @Test void failedRegistrationCannotLeaveAnOpenChannelFalselyUp() throws Exception {
        doThrow(new AmqpConnectException(new IOException("unavailable"))).doNothing().when(consumer).start();
        assertThatThrownBy(() -> broker.consume(database)).isInstanceOf(IOException.class);
        assertThat(broker.consumerAvailable()).isFalse();
        broker.consume(database);
        verify(consumer, times(2)).start();
    }

    /**
     * 验证恢复期间关闭会销毁官方容器并撤销就绪状态，避免遗留消费者资源。
     */
    @Test void closeDuringRecoveryDestroysTheContainer() {
        when(consumer.isRunning()).thenReturn(false);
        broker.close();
        verify(consumer).destroy();
        assertThat(broker.consumerAvailable()).isFalse();
    }

    /**
     * 验证畸形 JSON 被拒绝且不重新入队，不写数据库或发送成功确认。
     *
     * @throws Exception 调用消费注册、监听器或校验 AMQP 通道替身失败
     */
    @Test void malformedMessageIsDeadLetteredWithoutRequeueOrDatabaseWrite() throws Exception {
        deliveries().onMessage(delivery("event-a", "{broken"), channel);
        verify(channel).basicReject(7, false);
        verifyNoInteractions(database);
        verify(channel, never()).basicAck(7, false);
    }

    /**
     * 验证持久化失败只拒绝投递，不能把未落库消息确认成成功。
     *
     * @throws Exception 调用消费注册、监听器或校验 AMQP 通道替身失败
     */
    @Test void failedPersistenceIsRejectedAndNeverAcknowledgedAsSuccess() throws Exception {
        when(database.update(anyString(), eq("event-a"), eq("synthetic")))
                .thenThrow(new DataAccessResourceFailureException("unavailable"));
        deliveries().onMessage(delivery("event-a", "{\"eventId\":\"event-a\",\"payload\":\"synthetic\"}"), channel);
        verify(channel).basicReject(7, false);
        verify(channel, never()).basicAck(7, false);
    }

    /**
     * 验证数据库写入严格先于消息确认，避免确认后丢失事件。
     *
     * @throws Exception 调用消费注册、监听器或校验 AMQP 通道替身失败
     */
    @Test void successfulPersistencePrecedesAcknowledgement() throws Exception {
        deliveries().onMessage(delivery("event-a", "{\"eventId\":\"event-a\",\"payload\":\"synthetic\"}"), channel);
        var order = inOrder(database, channel);
        order.verify(database).update(anyString(), eq("event-a"), eq("synthetic"));
        order.verify(channel).basicAck(7, false);
    }

    /**
     * 从官方容器捕获实际注册的监听器，以相同消费入口验证拒绝和确认合同。
     *
     * @return 容器已注册且使用手动确认的消息监听器
     * @throws Exception 注册合成消费者失败
     */
    private ChannelAwareMessageListener deliveries() throws Exception {
        broker.consume(database);
        var listener = ArgumentCaptor.forClass(ChannelAwareMessageListener.class);
        verify(consumer).setMessageListener(listener.capture());
        return listener.getValue();
    }

    /**
     * 构造带稳定投递标签的合成 JSON 消息，使身份校验与通道确认可对应。
     *
     * @param eventId 同时供消息属性和正文校验的合成事件身份
     * @param body 供正常解码或畸形输入场景使用的原始正文
     * @return 投递标签固定为 7 的合成 JSON 消息
     */
    private Message delivery(String eventId, String body) {
        var properties = new MessageProperties();
        properties.setMessageId(eventId);
        properties.setContentType("application/json");
        properties.setDeliveryTag(7);
        return new Message(body.getBytes(StandardCharsets.UTF_8), properties);
    }
}
