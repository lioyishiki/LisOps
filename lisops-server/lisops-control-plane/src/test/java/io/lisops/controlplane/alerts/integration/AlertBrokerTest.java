package io.lisops.controlplane.alerts.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.sun.net.httpserver.HttpServer;
import io.lisops.controlplane.alerts.dto.AlertPublishCoordinates;
import io.lisops.controlplane.alerts.dto.AlertPublishLease;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.integration.DependencyProperties;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.ChannelCallback;
import org.springframework.amqp.rabbit.core.RabbitOperations;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 验证官方模板的关联 future 与 returned 结果投影，不伪造原生客户端回调实现。 */
class AlertBrokerTest {
    private HttpServer management;
    private AlertBroker broker;
    private final Channel channel = mock(Channel.class);
    private final RabbitTemplate template = mock(RabbitTemplate.class);
    private final RabbitOperations operations = mock(RabbitOperations.class);
    private String topology = "{\"durable\":true,\"type\":\"direct\",\"arguments\":{},\"effective_policy_definition\":{}}";

    /**
     * 创建回环管理事实夹具，仅替换明确的官方操作接口。
     *
     * @throws Exception 启动回环管理 HTTP 服务或配置 AMQP 通道替身失败
     */
    @BeforeEach void setUp() throws Exception {
        management = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        management.createContext("/", exchange -> {
            byte[] body = topology.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        management.start();
        var runtime = mock(RuntimeProperties.class);
        when(runtime.environment()).thenReturn("local");
        var dependencies = mock(DependencyProperties.class);
        when(dependencies.broker()).thenReturn(new DependencyProperties.Broker("127.0.0.1", 5672,
                "synthetic-user", "synthetic-test-secret", "/", Duration.ofSeconds(2)));
        broker = new AlertBroker(runtime, dependencies, new ObjectMapper().registerModule(new io.lisops.foundation.http.EntityIdJsonModule()), template,
                "http://127.0.0.1:" + management.getAddress().getPort());
        when(channel.getNextPublishSeqNo()).thenReturn(1L);
        when(template.invoke(any())).thenAnswer(call ->
                call.<RabbitOperations.OperationsCallback<AlertBroker.Outcome>>getArgument(0).doInRabbit(operations));
        when(operations.execute(any())).thenAnswer(call -> call.<ChannelCallback<Object>>getArgument(0).doInRabbit(channel));
    }

    /** 停止测试自己的管理 HTTP 资源。 */
    @AfterEach void tearDown() {
        if (broker != null) broker.close();
        if (management != null) management.stop(0);
        Thread.interrupted();
    }

    /** 同尝试退回后收到 ACK 仍不能发布成功。 */
    @Test void returnFollowedByAckIsNotPublished() {
        complete(true, true, false, false);
        var outcome = broker.publish(pending(), coordinates -> {});
        assertThat(outcome.published()).isFalse();
        assertThat(outcome.returned()).isTrue();
        assertThat(outcome.confirmed()).isTrue();
    }

    /**
     * 未退回的 ACK 必须通过原队列屏障，且坐标先于实际发送保存。
     *
     * @throws Exception 配置发送回调或校验 AMQP 队列屏障失败
     */
    @Test void orderedAckWithoutReturnIsPublished() throws Exception {
        var coordinates = new ArrayList<AlertPublishCoordinates>();
        doAnswer(call -> {
            assertThat(coordinates).hasSize(2);
            assertThat(coordinates.getLast().sequence()).isEqualTo(1);
            var message = call.<Message>getArgument(2);
            assertThat(message.getMessageProperties().getDeliveryMode()).isEqualTo(org.springframework.amqp.core.MessageDeliveryMode.PERSISTENT);
            call.<CorrelationData>getArgument(3).getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(operations).send(anyString(), eq("alert"), any(Message.class), any(CorrelationData.class));
        assertThat(broker.publish(pending(), coordinates::add).published()).isTrue();
        verify(channel).queueDeclarePassive("lisops.local.alerts");
        assertThat(coordinates.getFirst().sequence()).isZero();
    }

    /** NACK 不能成功；即使 future 先完成，只要读取时已退回仍不能成功。 */
    @Test void nackAndReorderedReturnRemainUncertain() {
        complete(false, false, false, false);
        assertThat(broker.publish(pending(), coordinates -> {}).published()).isFalse();
        complete(true, true, true, false);
        assertThat(broker.publish(pending(), coordinates -> {}).published()).isFalse();
    }

    /** 管理策略出现备用交换器时，在发送前停止。 */
    @Test void alternateExchangePolicyStopsPublishing() {
        topology = "{\"durable\":true,\"type\":\"direct\",\"arguments\":{},\"effective_policy_definition\":{\"alternate-exchange\":\"hidden\"}}";
        assertThat(broker.publish(pending(), coordinates -> {}).published()).isFalse();
        verify(operations, never()).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    }

    /** 官方关联失败或退回身份不一致均不能变成当前尝试的成功。 */
    @Test void failedAndMismatchedCorrelationNeverPublish() {
        doAnswer(call -> {
            call.<CorrelationData>getArgument(3).getFuture().completeExceptionally(new IllegalStateException("synthetic shutdown"));
            return null;
        }).when(operations).send(anyString(), eq("alert"), any(Message.class), any(CorrelationData.class));
        assertThat(broker.publish(pending(), coordinates -> {}).reason()).isEqualTo("CONNECTION_UNCERTAIN");
        complete(true, true, false, true);
        assertThat(broker.publish(pending(), coordinates -> {}).reason()).isEqualTo("CONFIRM_ASSOCIATION_UNKNOWN");
    }

    /**
     * 没有真实发布序号时不发送，不伪造关联成功。
     *
     * @throws Exception 配置通道发布序号或校验消息发送替身失败
     */
    @Test void unknownSequenceNeverPublishes() throws Exception {
        when(channel.getNextPublishSeqNo()).thenReturn(0L);
        assertThat(broker.publish(pending(), coordinates -> {}).reason()).isEqualTo("CONFIRM_ASSOCIATION_UNKNOWN");
        verify(operations, never()).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    }

    /** 等待超时保留待发；中断不被吞掉。 */
    @Test void timeoutAndInterruptRemainUnpublished() {
        assertThat(broker.publish(pending(), coordinates -> {}).reason()).isEqualTo("CONFIRM_TIMEOUT");
        Thread.currentThread().interrupt();
        assertThat(broker.publish(pending(), coordinates -> {}).published()).isFalse();
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
    }

    /** 存储层不能接收退回且已发布的矛盾结果。 */
    @Test void contradictoryOutcomeIsRejected() {
        assertThatThrownBy(() -> new AlertBroker.Outcome(true, true, true, "ACK_ROUTED")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AlertBroker.Outcome(true, false, null, "ACK_ROUTED")).isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * 设置标准官方回执对象；故意错序时也在调用返回前完成，验证读取顺序。
     *
     * @param ack 是否 ACK
     * @param returned 是否退回
     * @param futureFirst 是否先完成 future
     * @param mismatched 是否损坏退回身份
     */
    private void complete(boolean ack, boolean returned, boolean futureFirst, boolean mismatched) {
        doAnswer(call -> {
            var correlation = call.<CorrelationData>getArgument(3);
            var message = call.<Message>getArgument(2);
            if (futureFirst) correlation.getFuture().complete(new CorrelationData.Confirm(ack, null));
            if (returned) {
                if (mismatched) {
                    var wrong = new MessageProperties();
                    wrong.setMessageId("synthetic-wrong-event");
                    message = new Message(message.getBody(), wrong);
                }
                correlation.setReturned(new ReturnedMessage(message, 312, "NO_ROUTE", "alerts", "alert"));
            }
            correlation.getFuture().complete(new CorrelationData.Confirm(ack, null));
            return null;
        }).when(operations).send(anyString(), eq("alert"), any(Message.class), any(CorrelationData.class));
    }

    /**
     * 创建无实际权限的合成事件租约。
     *
     * @return 独立事件和尝试
     */
    private static AlertPublishLease pending() {
        return new AlertPublishLease(nextId(), nextId(), 1, "{}");
    }
}
