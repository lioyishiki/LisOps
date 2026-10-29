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

    @Test void registeredOpenChannelIsNotRegisteredTwice() throws Exception {
        broker.consume(database);
        when(consumer.isRunning()).thenReturn(true);
        when(consumer.getActiveConsumerCount()).thenReturn(1);
        broker.consume(database);
        assertThat(broker.consumerAvailable()).isTrue();
        verify(consumer, times(1)).start();
    }

    @Test void cancelledConsumerIsReregisteredByOfficialContainer() throws Exception {
        broker.consume(database);
        broker.cancelConsumer();
        verify(consumer).stop();
        when(consumer.isRunning()).thenReturn(false);
        broker.consume(database);
        verify(consumer, times(2)).start();
    }

    @Test void openContainerWithoutAnActiveConsumerCannotReportReady() throws Exception {
        when(consumer.isRunning()).thenReturn(true);
        when(consumer.getActiveConsumerCount()).thenReturn(0);
        assertThat(broker.consumerAvailable()).isFalse();
        when(consumer.getActiveConsumerCount()).thenReturn(1);
        assertThat(broker.consumerAvailable()).isTrue();
    }

    @Test void explicitCancelClearsStatusAndNextTickRegistersAgain() throws Exception {
        broker.consume(database);
        broker.cancelConsumer();
        assertThat(broker.consumerAvailable()).isFalse();
        broker.consume(database);
        verify(consumer, times(2)).start();
    }

    @Test void failedRegistrationCannotLeaveAnOpenChannelFalselyUp() throws Exception {
        doThrow(new AmqpConnectException(new IOException("unavailable"))).doNothing().when(consumer).start();
        assertThatThrownBy(() -> broker.consume(database)).isInstanceOf(IOException.class);
        assertThat(broker.consumerAvailable()).isFalse();
        broker.consume(database);
        verify(consumer, times(2)).start();
    }

    @Test void closeDuringRecoveryDestroysTheContainer() {
        when(consumer.isRunning()).thenReturn(false);
        broker.close();
        verify(consumer).destroy();
        assertThat(broker.consumerAvailable()).isFalse();
    }

    @Test void malformedMessageIsDeadLetteredWithoutRequeueOrDatabaseWrite() throws Exception {
        deliveries().onMessage(delivery("event-a", "{broken"), channel);
        verify(channel).basicReject(7, false);
        verifyNoInteractions(database);
        verify(channel, never()).basicAck(7, false);
    }

    @Test void failedPersistenceIsRejectedAndNeverAcknowledgedAsSuccess() throws Exception {
        when(database.update(anyString(), eq("event-a"), eq("synthetic")))
                .thenThrow(new DataAccessResourceFailureException("unavailable"));
        deliveries().onMessage(delivery("event-a", "{\"eventId\":\"event-a\",\"payload\":\"synthetic\"}"), channel);
        verify(channel).basicReject(7, false);
        verify(channel, never()).basicAck(7, false);
    }

    @Test void successfulPersistencePrecedesAcknowledgement() throws Exception {
        deliveries().onMessage(delivery("event-a", "{\"eventId\":\"event-a\",\"payload\":\"synthetic\"}"), channel);
        var order = inOrder(database, channel);
        order.verify(database).update(anyString(), eq("event-a"), eq("synthetic"));
        order.verify(channel).basicAck(7, false);
    }

    private ChannelAwareMessageListener deliveries() throws Exception {
        broker.consume(database);
        var listener = ArgumentCaptor.forClass(ChannelAwareMessageListener.class);
        verify(consumer).setMessageListener(listener.capture());
        return listener.getValue();
    }

    private Message delivery(String eventId, String body) {
        var properties = new MessageProperties();
        properties.setMessageId(eventId);
        properties.setContentType("application/json");
        properties.setDeliveryTag(7);
        return new Message(body.getBytes(StandardCharsets.UTF_8), properties);
    }
}
