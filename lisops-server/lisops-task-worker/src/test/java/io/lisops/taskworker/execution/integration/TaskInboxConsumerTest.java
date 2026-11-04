package io.lisops.taskworker.execution.integration;

import com.rabbitmq.client.Channel;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.taskworker.execution.repository.TaskInboxRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 验证消费确认严格位于持久事务之后，毒消息与冲突身份不能进入执行。 */
class TaskInboxConsumerTest {
    private final TaskInboxRepository inbox = mock(TaskInboxRepository.class);
    private final RuntimeProperties runtime = new RuntimeProperties("task-worker", "worker-test", "test", null, null, null);

    /** 持久接收失败时不得向Broker发送成功确认。 */
    @Test void acknowledgesOnlyAfterCommittedInbox() throws Exception {
        Channel channel = mock(Channel.class);
        try (Fixture fixture = fixture()) {
            fixture.consumer.accept(message(valid()), channel);
            var ordered = inOrder(inbox, channel);
            ordered.verify(inbox).receive(any()); ordered.verify(channel).basicAck(7, false);
            doThrow(new DataAccessResourceFailureException("synthetic DB unavailable")).when(inbox).receive(any());
            clearInvocations(channel);
            assertThrows(DataAccessResourceFailureException.class, () -> fixture.consumer.accept(message(valid()), channel));
            verifyNoInteractions(channel);
        }
    }

    /** 重复键、额外字段、数值ID及消息属性不一致均明确拒绝。 */
    @Test void rejectsPoisonAndAmbiguousIdentity() {
        try (Fixture fixture = fixture()) {
            assertEquals("9007199254740993", fixture.consumer.decode(message(valid())).eventId().toString());
            for (String invalid : java.util.List.of(valid().replace("\"taskId\":", "\"extra\":0,\"taskId\":"),
                    valid().replace("\"9007199254740994\"", "9007199254740994"),
                    valid().replace("\"eventId\":", "\"eventId\":\"1\",\"eventId\":"), valid() + " {}"))
                assertThrows(AmqpRejectAndDontRequeueException.class, () -> fixture.consumer.decode(message(invalid)));
            Message mismatched = message(valid()); mismatched.getMessageProperties().setMessageId("1");
            assertThrows(AmqpRejectAndDontRequeueException.class, () -> fixture.consumer.decode(mismatched));
        }
    }

    /** 组装不启动真实连接的官方容器。 @return 可关闭夹具 */
    private Fixture fixture() { return new Fixture(new TaskInboxConsumer(mock(ConnectionFactory.class), inbox, runtime, new SimpleMeterRegistry())); }
    /** 生成无凭据的合成事件。 @return 稳定事件 JSON */
    private String valid() { return "{\"eventId\":\"9007199254740993\",\"taskId\":\"9007199254740994\",\"recoveryGeneration\":\"" + "g".repeat(43) + "\"}"; }
    /** 组装固定消息属性。 @param body 原始JSON @return 消息 */
    private Message message(String body) {
        MessageProperties properties = new MessageProperties(); properties.setContentType("application/json");
        properties.setMessageId("9007199254740993"); properties.setDeliveryTag(7);
        return new Message(body.getBytes(StandardCharsets.UTF_8), properties);
    }
    /** 测试结束仅关闭自己的容器。 */
    private record Fixture(TaskInboxConsumer consumer) implements AutoCloseable { @Override public void close() { consumer.close(); } }
}
