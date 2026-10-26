package io.lisops.foundation.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.CancelCallback;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.DeliverCallback;
import com.rabbitmq.client.Delivery;
import com.rabbitmq.client.Envelope;
import com.rabbitmq.client.ShutdownListener;
import com.rabbitmq.client.ShutdownSignalException;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

/** 验证消费登记恢复、迟到回调、关闭清理以及坏消息和落库失败的拒绝路径。 */
class EventBrokerRecoveryTest {
    private EventBroker broker;
    private Connection connection;
    private Channel channel;
    private JdbcTemplate database;

    /**
     * 建立可控制消息连接、通道和数据库结果的消费者夹具。
     *
     * @throws Exception 模拟消息通道操作或交付回调执行失败
     */
    @BeforeEach void configure() throws Exception {
        ConnectionFactory factory = mock(ConnectionFactory.class);
        connection = mock(Connection.class);
        channel = mock(Channel.class);
        database = mock(JdbcTemplate.class);
        when(factory.newConnection(anyString())).thenReturn(connection);
        when(connection.isOpen()).thenReturn(true);
        when(connection.createChannel()).thenReturn(channel);
        when(channel.isOpen()).thenReturn(true);
        when(channel.basicConsume(anyString(), anyBoolean(), any(DeliverCallback.class), any(CancelCallback.class)))
                .thenReturn("consumer-1", "consumer-2", "consumer-3");
        broker = new EventBroker("lisops.test.foundation", 500, new ObjectMapper(), factory);
    }

    /**
     * 验证已有有效消费登记不会重复 basicConsume。
     *
     * @throws Exception 模拟消息通道操作或交付回调执行失败
     */
    @Test void registeredOpenChannelIsNotRegisteredTwice() throws Exception {
        broker.consume(database);
        broker.consume(database);
        assertThat(broker.consumerAvailable()).isTrue();
        verify(channel, times(1)).basicConsume(anyString(), eq(false), any(DeliverCallback.class), any(CancelCallback.class));
    }

    /**
     * 验证取消后可复用通道重新登记，旧取消回调不会误清新登记。
     *
     * @throws Exception 模拟消息通道操作或交付回调执行失败
     */
    @Test void cancelledConsumerIsReregisteredOnItsStillOpenChannel() throws Exception {
        broker.consume(database);
        ArgumentCaptor<CancelCallback> cancellations = ArgumentCaptor.forClass(CancelCallback.class);
        verify(channel).basicConsume(anyString(), eq(false), any(DeliverCallback.class), cancellations.capture());
        cancellations.getValue().handle("consumer-1");
        assertThat(broker.consumerAvailable()).isFalse();
        broker.consume(database);
        assertThat(broker.consumerAvailable()).isTrue();
        verify(connection, times(1)).createChannel();
        verify(channel, times(2)).basicConsume(anyString(), eq(false), any(DeliverCallback.class), any(CancelCallback.class));
        cancellations.getValue().handle("consumer-1");
        assertThat(broker.consumerAvailable()).isTrue();
    }

    /**
     * 验证通道关闭清理旧登记，恢复后重新登记才报告成功。
     *
     * @throws Exception 模拟消息通道操作或交付回调执行失败
     */
    @Test void shutdownDoesNotLeaveAStaleRegisteredStatusAfterChannelRecovery() throws Exception {
        broker.consume(database);
        ArgumentCaptor<ShutdownListener> shutdown = ArgumentCaptor.forClass(ShutdownListener.class);
        verify(channel).addShutdownListener(shutdown.capture());
        shutdown.getValue().shutdownCompleted(new ShutdownSignalException(false, false, null, null));
        assertThat(broker.consumerAvailable()).isFalse();
        broker.consume(database);
        assertThat(broker.consumerAvailable()).isTrue();
        verify(channel, times(2)).basicConsume(anyString(), eq(false), any(DeliverCallback.class), any(CancelCallback.class));
    }

    /**
     * 验证主动取消清除登记，下一次调度可恢复消费。
     *
     * @throws Exception 模拟消息通道操作或交付回调执行失败
     */
    @Test void explicitCancelClearsStatusAndNextTickRegistersAgain() throws Exception {
        broker.consume(database);
        broker.cancelConsumer();
        verify(channel).basicCancel("consumer-1");
        assertThat(broker.consumerAvailable()).isFalse();
        broker.consume(database);
        assertThat(broker.consumerAvailable()).isTrue();
    }

    /**
     * 验证登记失败时即使通道仍打开也不能报告消费可用。
     *
     * @throws Exception 模拟消息通道操作或交付回调执行失败
     */
    @Test void failedRegistrationCannotLeaveAnOpenChannelFalselyUp() throws Exception {
        when(channel.basicConsume(anyString(), anyBoolean(), any(DeliverCallback.class), any(CancelCallback.class)))
                .thenThrow(new IOException("unavailable")).thenReturn("consumer-recovered");
        assertThatThrownBy(() -> broker.consume(database)).isInstanceOf(IOException.class);
        assertThat(broker.consumerAvailable()).isFalse();
        broker.consume(database);
        assertThat(broker.consumerAvailable()).isTrue();
    }

    /**
     * 验证连接恢复期间关闭组件仍中止客户端并清理消费状态。
     *
     * @throws Exception 模拟消息通道操作或交付回调执行失败
     */
    @Test void closeDuringRecoveryStopsRecoveryEvenWhenConnectionIsNotOpen() throws Exception {
        broker.consume(database);
        when(connection.isOpen()).thenReturn(false);
        broker.close();
        verify(connection).abort(500);
        assertThat(broker.consumerAvailable()).isFalse();
    }

    /**
     * 验证非法消息直接拒绝到死信，不重入队列、不落库也不确认成功。
     *
     * @throws Exception 模拟消息通道操作或交付回调执行失败
     */
    @Test void malformedMessageIsDeadLetteredWithoutRequeueOrDatabaseWrite() throws Exception {
        DeliverCallback deliveries = deliveries();
        deliveries.handle("consumer-1", delivery("event-a", "{broken"));
        verify(channel).basicReject(7, false);
        verify(database, never()).update(anyString(), any(Object[].class));
        verify(channel, never()).basicAck(7, false);
    }

    /**
     * 验证数据库失败的消息被拒绝且不会发送成功确认。
     *
     * @throws Exception 模拟消息通道操作或交付回调执行失败
     */
    @Test void failedPersistenceIsRejectedAndNeverAcknowledgedAsSuccess() throws Exception {
        when(database.update(anyString(), eq("event-a"), eq("synthetic"))).thenThrow(new DataAccessResourceFailureException("unavailable"));
        DeliverCallback deliveries = deliveries();
        deliveries.handle("consumer-1", delivery("event-a", "{\"eventId\":\"event-a\",\"payload\":\"synthetic\"}"));
        verify(channel).basicReject(7, false);
        verify(channel, never()).basicAck(7, false);
    }

    /**
     * 登记消费者并捕获真实交付回调，供拒绝路径测试直接触发。
     *
     * @return 本例 basicConsume 已登记并被捕获的消息交付回调
     * @throws Exception 模拟消息通道操作或交付回调执行失败
     */
    private DeliverCallback deliveries() throws Exception {
        broker.consume(database);
        ArgumentCaptor<DeliverCallback> deliveries = ArgumentCaptor.forClass(DeliverCallback.class);
        verify(channel).basicConsume(anyString(), eq(false), deliveries.capture(), any(CancelCallback.class));
        return deliveries.getValue();
    }

    /**
     * 构造带指定正文、消息标识和固定交付标签的消息夹具。
     *
     * @param eventId 同时用于消息属性和数据库幂等判断的事件标识
     * @param body 本例注入的消息原始 JSON 文本，可故意不合法
     * @return 指定标识及正文、固定交付标签 7 的消息交付夹具
     */
    private static Delivery delivery(String eventId, String body) {
        var properties = new AMQP.BasicProperties.Builder().messageId(eventId).contentType("application/json").build();
        return new Delivery(new Envelope(7, false, "exchange", "event"), properties, body.getBytes(StandardCharsets.UTF_8));
    }
}
