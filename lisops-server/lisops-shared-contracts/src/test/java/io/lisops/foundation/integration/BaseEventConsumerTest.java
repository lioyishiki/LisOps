package io.lisops.foundation.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** 验证消息消费者失败、恢复和后续通道失效时不会残留成功状态。 */
class BaseEventConsumerTest {
    /**
     * 模拟消息不可用、恢复和登记失效，断言状态始终反映真实消费能力。
     *
     * @throws Exception 模拟消费者通道操作失败
     */
    @Test void failureRecoveryAndLaterShutdownDoNotLeaveAnUpStatus() throws Exception {
        EventBroker broker = mock(EventBroker.class);
        JdbcTemplate database = mock(JdbcTemplate.class);
        BaseEventConsumer consumer = new BaseEventConsumer(broker, database);
        doThrow(new IOException("unavailable")).doNothing().when(broker).consume(database);
        consumer.connectConsumer();
        assertThat(consumer.status()).isEqualTo("BROKER_UNAVAILABLE");
        when(broker.consumerAvailable()).thenReturn(true);
        consumer.connectConsumer();
        assertThat(consumer.status()).isEqualTo("UP");
        when(broker.consumerAvailable()).thenReturn(false);
        assertThat(consumer.state().status()).isEqualTo("BROKER_UNAVAILABLE");
        assertThat(consumer.state().registered()).isFalse();
    }
}
