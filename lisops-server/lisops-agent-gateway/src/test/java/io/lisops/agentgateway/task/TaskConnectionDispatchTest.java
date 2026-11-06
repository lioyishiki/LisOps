package io.lisops.agentgateway.task;

import static io.lisops.agentgateway.task.TaskTestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lisops.agentgateway.auth.AgentControlClient;
import io.lisops.agentgateway.auth.AgentCredentialVerifier.AuthenticatedConnection;
import io.lisops.agentgateway.connection.AgentConnections;
import io.lisops.agentgateway.connection.AgentRoute;
import io.lisops.agentgateway.connection.GatewayMetrics;
import io.lisops.agentgateway.connection.RouteLeaseRepository;
import io.lisops.foundation.http.ApiException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/** 验证已选择 owner 的任务在写入 WSS 前仍绑定实际凭据、主机和精确会话。 */
class TaskConnectionDispatchTest {
    private final AgentControlClient identity = mock(AgentControlClient.class);
    private final RouteLeaseRepository routes = mock(RouteLeaseRepository.class);
    private final WebSocketSession socket = mock(WebSocketSession.class);
    private final AgentRoute original = route("gateway-a");
    private final AgentConnections connections = new AgentConnections(identity, routes, JSON,
            new GatewayMetrics(new SimpleMeterRegistry()), mock(TaskReportRelay.class));
    private ObjectNode claim;

    /**
     * 建立真正的本地会话，清除 READY 后只观察任务发送。
     * @throws Exception 样例读取或套接字初始化失败
     */
    @BeforeEach void prepare() throws Exception {
        claim = claim(); when(socket.getId()).thenReturn("task-socket"); when(socket.isOpen()).thenReturn(true);
        when(identity.valid(original, CREDENTIAL)).thenReturn(true); when(routes.register(original)).thenReturn(true);
        when(routes.isCurrent(original)).thenReturn(true);
        when(identity.authenticate(AGENT_ID, CREDENTIAL)).thenReturn(JSON.createObjectNode().put("hostId", HOST_ID));
        connections.open(socket, new AuthenticatedConnection(original, CREDENTIAL)); clearInvocations(socket);
    }

    /** 回收连接及其验证线程，保证测试不遗留会话资源。 */
    @AfterEach void close() { connections.close(); }

    /**
     * 只有匹配真实主机和有效凭据的原始命令才写入原会话。
     * @throws Exception JSON 读取或模拟套接字发送失败
     */
    @Test void trustedClaimWritesOriginalDispatchPayload() throws Exception {
        assertTrue(connections.dispatchTask(original, claim).path("sent").booleanValue());
        var message = ArgumentCaptor.forClass(TextMessage.class); verify(socket).sendMessage(message.capture());
        var envelope = JSON.readTree(message.getValue().getPayload());
        assertEquals("TASK_DISPATCH", envelope.path("type").asText());
        assertEquals(claim.path("dispatch"), envelope.path("payload"));
        verify(identity).authenticate(AGENT_ID, CREDENTIAL);
    }

    /**
     * 领取合同中的 hostId 不能覆盖从实际长期凭据认证得到的主机归属。
     * @throws Exception 模拟套接字发送失败
     */
    @Test void claimCannotOverrideAuthenticatedHost() throws Exception {
        ((ObjectNode) claim.path("dispatch")).put("hostId", "9007199254740996");
        assertEquals("AGENT_OFFLINE", assertThrows(ApiException.class, () -> connections.dispatchTask(original, claim)).code());
        verify(socket, never()).sendMessage(any());
    }

    /**
     * 即使其他身份和上游检查相同，另一个网关也不能借用当前实例的会话。
     * @throws Exception 模拟套接字发送失败
     */
    @Test void differentGatewayCannotBorrowSameConnectionIdentity() throws Exception {
        var foreignOwner = new AgentRoute(AGENT_ID, "gateway-b", original.connectionId(), original.epoch(),
                original.leaseExpiresAt(), GENERATION);
        when(routes.isCurrent(foreignOwner)).thenReturn(true); when(identity.valid(foreignOwner, CREDENTIAL)).thenReturn(true);
        assertEquals("AGENT_OFFLINE", assertThrows(ApiException.class, () -> connections.dispatchTask(foreignOwner, claim)).code());
        verify(socket, never()).sendMessage(any());
    }

    /**
     * 写入前任一连接条件失效都必须拒绝，不把已经批准当作当前身份授权。
     * @param mismatch 被撤销或替换的可信条件
     * @throws Exception 模拟套接字发送失败
     */
    @ParameterizedTest @ValueSource(strings = {"credential", "route", "closed", "connection", "generation"})
    void staleOrRevokedConnectionNeverReceivesTask(String mismatch) throws Exception {
        AgentRoute expected = original;
        switch (mismatch) {
            case "credential" -> when(identity.valid(original, CREDENTIAL)).thenReturn(false);
            case "route" -> when(routes.isCurrent(original)).thenReturn(false);
            case "closed" -> when(socket.isOpen()).thenReturn(false);
            case "generation" -> ((ObjectNode) claim.path("dispatch")).put("recoveryGeneration", "h".repeat(43));
            default -> expected = new AgentRoute(AGENT_ID, original.gatewayId(), "different-connection", original.epoch(),
                    original.leaseExpiresAt(), GENERATION);
        }
        var target = expected;
        assertEquals("AGENT_OFFLINE", assertThrows(ApiException.class, () -> connections.dispatchTask(target, claim)).code());
        verify(socket, never()).sendMessage(any());
    }

    /**
     * 取消只携带执行身份三字段，不能夹带派发参数或重新启动命令。
     * @throws Exception JSON 读取或模拟套接字发送失败
     */
    @Test void cancellationSendsOnlyOriginalExecutionIdentity() throws Exception {
        claim.put("cancel", true); connections.dispatchTask(original, claim);
        var message = ArgumentCaptor.forClass(TextMessage.class); verify(socket).sendMessage(message.capture());
        var envelope = JSON.readTree(message.getValue().getPayload()); var payload = envelope.path("payload");
        assertEquals("TASK_CANCEL", envelope.path("type").asText()); assertEquals(3, payload.size());
        for (String field : new String[]{"taskId", "attempt", "commandHash"})
            assertEquals(claim.path("dispatch").path(field), payload.path(field));
    }
}
