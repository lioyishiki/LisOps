package io.lisops.controlplane.alerts.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.*;
import com.sun.net.httpserver.HttpServer;
import io.lisops.controlplane.alerts.repository.AlertOutboxRepository;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.integration.DependencyProperties;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 合成原生客户端回调顺序，仅验证本地仲裁，不冒充真实Broker故障结果。 */
class AlertBrokerTest {
    private HttpServer management;
    private AlertBroker broker;
    private final Channel channel=mock(Channel.class);
    private final AtomicReference<ReturnCallback> returned=new AtomicReference<>();
    private final AtomicReference<ConfirmCallback> acknowledged=new AtomicReference<>();
    private final AtomicReference<ConfirmCallback> rejected=new AtomicReference<>();
    private String topology="{\"durable\":true,\"type\":\"direct\",\"arguments\":{},\"effective_policy_definition\":{}}";

    /**
     * 仅启动回环管理API夹具，并替换消息连接为明确的mock。
     * @throws Exception 夹具初始化失败
     */
    @BeforeEach void setUp() throws Exception {
        management=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        management.createContext("/",exchange->{ byte[] response=topology.getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(200,response.length); try(var output=exchange.getResponseBody()) { output.write(response); } }); management.start();
        var runtime=mock(RuntimeProperties.class); when(runtime.environment()).thenReturn("local");
        var dependencies=mock(DependencyProperties.class);
        when(dependencies.broker()).thenReturn(new DependencyProperties.Broker("127.0.0.1",5672,"synthetic-user","synthetic-test-secret","/",Duration.ofSeconds(2)));
        broker=new AlertBroker(runtime,dependencies,new ObjectMapper(),"http://127.0.0.1:"+management.getAddress().getPort());
        var connection=mock(Connection.class); when(connection.isOpen()).thenReturn(true); when(connection.createChannel()).thenReturn(channel);
        ReflectionTestUtils.setField(broker,"connection",connection); when(channel.getNextPublishSeqNo()).thenReturn(1L);
        doAnswer(call->{ returned.set(call.getArgument(0)); return null; }).when(channel).addReturnListener(any(ReturnCallback.class));
        doAnswer(call->{ acknowledged.set(call.getArgument(0)); rejected.set(call.getArgument(1)); return null; }).when(channel).addConfirmListener(any(ConfirmCallback.class),any(ConfirmCallback.class));
    }
    /** 停止夹具HTTP与客户端连接池。 */
    @AfterEach void tearDown() { if (broker!=null) broker.close(); if (management!=null) management.stop(0); }
    /** 同attempt先return后ACK始终保持未published。 */
    @Test void returnFollowedByAckIsNotPublished() throws Exception {
        var pending=pending();
        doAnswer(call->{ returned.get().handle(new Return(312,"NO_ROUTE","alerts","alert",call.getArgument(3),call.getArgument(4))); acknowledged.get().handle(1,false); return null; })
                .when(channel).basicPublish(anyString(),eq("alert"),eq(true),any(AMQP.BasicProperties.class),any(byte[].class));
        var outcome=broker.publish(pending,coordinates->{});
        assertThat(outcome.published()).isFalse(); assertThat(outcome.returned()).isTrue(); assertThat(outcome.confirmed()).isTrue();
    }
    /** 独立ACK且通道RPC屏障正常才允许发布成功。 */
    @Test void orderedAckWithoutReturnIsPublished() throws Exception {
        doAnswer(call->{ acknowledged.get().handle(1,false); return null; }).when(channel).basicPublish(anyString(),eq("alert"),eq(true),any(AMQP.BasicProperties.class),any(byte[].class));
        var outcome=broker.publish(pending(),coordinates->{});
        assertThat(outcome.published()).isTrue(); verify(channel).queueDeclarePassive("lisops.local.alerts");
    }
    /** NACK和ACK后排队的反序return都不可伪成功。 */
    @Test void nackAndReorderedReturnRemainUncertain() throws Exception {
        doAnswer(call->{ rejected.get().handle(1,false); return null; }).when(channel).basicPublish(anyString(),eq("alert"),eq(true),any(AMQP.BasicProperties.class),any(byte[].class));
        assertThat(broker.publish(pending(),coordinates->{}).published()).isFalse();
        doAnswer(call->{ acknowledged.get().handle(1,false); returned.get().handle(new Return(312,"NO_ROUTE","alerts","alert",call.getArgument(3),call.getArgument(4))); return null; })
                .when(channel).basicPublish(anyString(),eq("alert"),eq(true),any(AMQP.BasicProperties.class),any(byte[].class));
        assertThat(broker.publish(pending(),coordinates->{}).published()).isFalse();
    }
    /** Broker policy注入AE时在发送前拒绝。 */
    @Test void alternateExchangePolicyStopsPublishing() throws Exception {
        topology="{\"durable\":true,\"type\":\"direct\",\"arguments\":{},\"effective_policy_definition\":{\"alternate-exchange\":\"hidden\"}}";
        assertThat(broker.publish(pending(),coordinates->{}).published()).isFalse();
        verify(channel,never()).basicPublish(anyString(),anyString(),anyBoolean(),any(AMQP.BasicProperties.class),any(byte[].class));
    }
    /** 无法关联序号、回调队列满、断线均不可标成功。 */
    @Test void unknownConfirmationAndOverflowNeverPublish() throws Exception {
        doAnswer(call->{ acknowledged.get().handle(999,false); return null; }).when(channel).basicPublish(anyString(),eq("alert"),eq(true),any(AMQP.BasicProperties.class),any(byte[].class));
        assertThat(broker.publish(pending(),coordinates->{}).published()).isFalse();
        doAnswer(call->{ for(int count=0;count<17;count++) acknowledged.get().handle(1,false); return null; })
                .when(channel).basicPublish(anyString(),eq("alert"),eq(true),any(AMQP.BasicProperties.class),any(byte[].class));
        assertThat(broker.publish(pending(),coordinates->{}).published()).isFalse();
    }
    /** 存储层不能接收return且published的矛盾结果。 */
    @Test void contradictoryOutcomeIsRejected() {
        assertThatThrownBy(()->new AlertBroker.Outcome(true,true,true,"ACK_ROUTED")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new AlertBroker.Outcome(true,false,null,"ACK_ROUTED")).isInstanceOf(IllegalArgumentException.class);
    }
    /**
     * 创建完全合成的发布租约。
     * @return 独立事件/attempt
     */
    private static AlertOutboxRepository.Pending pending() { return new AlertOutboxRepository.Pending(UUID.randomUUID(),UUID.randomUUID(),1,"{}"); }
}
