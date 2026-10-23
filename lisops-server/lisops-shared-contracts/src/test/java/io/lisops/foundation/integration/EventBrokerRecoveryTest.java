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

class EventBrokerRecoveryTest {
    private EventBroker broker;
    private Connection connection;
    private Channel channel;
    private JdbcTemplate database;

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

    @Test void registeredOpenChannelIsNotRegisteredTwice() throws Exception {
        broker.consume(database);
        broker.consume(database);
        assertThat(broker.consumerAvailable()).isTrue();
        verify(channel, times(1)).basicConsume(anyString(), eq(false), any(DeliverCallback.class), any(CancelCallback.class));
    }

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

    @Test void explicitCancelClearsStatusAndNextTickRegistersAgain() throws Exception {
        broker.consume(database);
        broker.cancelConsumer();
        verify(channel).basicCancel("consumer-1");
        assertThat(broker.consumerAvailable()).isFalse();
        broker.consume(database);
        assertThat(broker.consumerAvailable()).isTrue();
    }

    @Test void failedRegistrationCannotLeaveAnOpenChannelFalselyUp() throws Exception {
        when(channel.basicConsume(anyString(), anyBoolean(), any(DeliverCallback.class), any(CancelCallback.class)))
                .thenThrow(new IOException("unavailable")).thenReturn("consumer-recovered");
        assertThatThrownBy(() -> broker.consume(database)).isInstanceOf(IOException.class);
        assertThat(broker.consumerAvailable()).isFalse();
        broker.consume(database);
        assertThat(broker.consumerAvailable()).isTrue();
    }

    @Test void closeDuringRecoveryStopsRecoveryEvenWhenConnectionIsNotOpen() throws Exception {
        broker.consume(database);
        when(connection.isOpen()).thenReturn(false);
        broker.close();
        verify(connection).abort(500);
        assertThat(broker.consumerAvailable()).isFalse();
    }

    @Test void malformedMessageIsDeadLetteredWithoutRequeueOrDatabaseWrite() throws Exception {
        DeliverCallback deliveries = deliveries();
        deliveries.handle("consumer-1", delivery("event-a", "{broken"));
        verify(channel).basicReject(7, false);
        verify(database, never()).update(anyString(), any(Object[].class));
        verify(channel, never()).basicAck(7, false);
    }

    @Test void failedPersistenceIsRejectedAndNeverAcknowledgedAsSuccess() throws Exception {
        when(database.update(anyString(), eq("event-a"), eq("synthetic"))).thenThrow(new DataAccessResourceFailureException("unavailable"));
        DeliverCallback deliveries = deliveries();
        deliveries.handle("consumer-1", delivery("event-a", "{\"eventId\":\"event-a\",\"payload\":\"synthetic\"}"));
        verify(channel).basicReject(7, false);
        verify(channel, never()).basicAck(7, false);
    }

    private DeliverCallback deliveries() throws Exception {
        broker.consume(database);
        ArgumentCaptor<DeliverCallback> deliveries = ArgumentCaptor.forClass(DeliverCallback.class);
        verify(channel).basicConsume(anyString(), eq(false), deliveries.capture(), any(CancelCallback.class));
        return deliveries.getValue();
    }

    private static Delivery delivery(String eventId, String body) {
        var properties = new AMQP.BasicProperties.Builder().messageId(eventId).contentType("application/json").build();
        return new Delivery(new Envelope(7, false, "exchange", "event"), properties, body.getBytes(StandardCharsets.UTF_8));
    }
}
