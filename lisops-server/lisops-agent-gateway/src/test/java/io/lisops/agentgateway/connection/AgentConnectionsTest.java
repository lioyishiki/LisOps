package io.lisops.agentgateway.connection;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.agentgateway.auth.AgentControlClient;
import io.lisops.agentgateway.auth.AgentCredentialVerifier.AuthenticatedConnection;
import io.lisops.agentgateway.protocol.ProtocolFailure;
import io.lisops.agentgateway.protocol.AgentEnvelope;
import io.lisops.foundation.http.ApiException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.TextMessage;

/** 验证控制面代次竞争、迟到连接和探测响应期间身份变化的拒绝路径。 */
class AgentConnectionsTest {
    /**
     * VM转发阻塞期间心跳仍能在独立接收路径完成，不将入队当成存储成功。
     * @throws Exception 模拟连接和异步线程等待失败
     */
    @Test void blockedMetricTransferDoesNotBlockHeartbeatOrAcknowledgeStorage() throws Exception {
        var control = mock(AgentControlClient.class); var routes = mock(RouteLeaseRepository.class);
        var connections = connections(control, routes); var socket = socket("metrics"); var authentication = authentication(1);
        var json = new ObjectMapper(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var heartbeatAck = new CountDownLatch(1); var metricAck = new CountDownLatch(1);
        when(control.valid(any(), anyString())).thenReturn(true); when(routes.register(any())).thenReturn(true);
        when(routes.isCurrent(any())).thenReturn(true); when(routes.renew(any())).thenReturn(true);
        when(control.heartbeat(any(), any(), anyString())).thenReturn(json.readTree("{\"accepted\":true,\"lastValidHeartbeatAt\":\"2026-10-27T00:00:00Z\"}"));
        when(control.metricBatch(any(), anyString(), any(), anyString())).thenAnswer(invocation -> {
            entered.countDown(); release.await(5, TimeUnit.SECONDS); return json.readTree("{\"points\":[]}");
        });
        doAnswer(invocation -> {
            String type = json.readTree(((TextMessage) invocation.getArgument(0)).getPayload()).path("type").asText();
            if ("HEARTBEAT_ACK".equals(type)) heartbeatAck.countDown();
            if ("METRICS_ACK".equals(type)) metricAck.countDown();
            return null;
        }).when(socket).sendMessage(any());
        try {
            connections.open(socket, authentication);
            var batch = new AgentEnvelope(1,"batch","9007199254740993",1,1,null,"METRICS_BATCH",Instant.now().toString(),json.createObjectNode());
            connections.receive("metrics",batch,json.writeValueAsString(batch)); assertTrue(entered.await(2,TimeUnit.SECONDS));
            var heartbeat = new AgentEnvelope(1,"heartbeat","9007199254740993",1,2,null,"HEARTBEAT",Instant.now().toString(),json.createObjectNode());
            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> connections.receive("metrics",heartbeat,json.writeValueAsString(heartbeat)));
            assertEquals(0,heartbeatAck.getCount()); assertEquals(1,metricAck.getCount());
            release.countDown(); assertTrue(metricAck.await(2,TimeUnit.SECONDS));
        } finally { release.countDown(); connections.close(); }
    }
    /**
     * 验证已过时分配不会登记路由或发送 READY，并立即关闭套接字。
     *
     * @throws Exception 套接字模拟调用或会话清理失败
     */
    @Test void staleAllocationCannotRegisterRouteOrEmitReady() throws Exception {
        var control = mock(AgentControlClient.class); var routes = mock(RouteLeaseRepository.class);
        var connections = connections(control, routes); var socket = socket("stale");
        var authentication = authentication(1);
        when(control.valid(authentication.route(), authentication.credential())).thenReturn(false);
        try {
            connections.open(socket, authentication);
            verify(routes, never()).register(any()); verify(socket, never()).sendMessage(any());
            verify(socket).close(any()); assertThrows(ProtocolFailure.class, () -> connections.session("stale"));
        } finally { connections.close(); }
    }

    /**
     * 验证路由登记期间控制面代次改变时释放路由且不发送 READY。
     *
     * @throws Exception 套接字模拟调用或会话清理失败
     */
    @Test void epochChangingDuringRouteRegistrationFailsClosedBeforeReady() throws Exception {
        var control = mock(AgentControlClient.class); var routes = mock(RouteLeaseRepository.class);
        var connections = connections(control, routes); var socket = socket("raced");
        var authentication = authentication(1);
        when(control.valid(authentication.route(), authentication.credential())).thenReturn(true, false);
        when(routes.register(authentication.route())).thenReturn(true);
        try {
            connections.open(socket, authentication);
            verify(routes).register(authentication.route()); verify(routes).release(authentication.route());
            verify(socket, never()).sendMessage(any()); verify(socket).close(any());
        } finally { connections.close(); }
    }

    /**
     * 验证迟到旧连接不会关闭已建立的较新本地会话。
     *
     * @throws Exception 套接字模拟调用或会话清理失败
     */
    @Test void delayedOlderConnectionNeverClosesNewerLocalSession() throws Exception {
        var control = mock(AgentControlClient.class); var routes = mock(RouteLeaseRepository.class);
        var connections = connections(control, routes);
        var newer = socket("newer"); var older = socket("older");
        var newAuthentication = authentication(2); var oldAuthentication = authentication(1);
        when(control.valid(any(), anyString())).thenReturn(true);
        when(routes.register(any())).thenReturn(true);
        try {
            connections.open(newer, newAuthentication); connections.open(older, oldAuthentication);
            assertNotNull(connections.session("newer")); verify(newer, never()).close(any());
        } finally { connections.close(); }
    }

    /**
     * 验证响应已到达但控制面身份失效时仍不返回探测成功。
     *
     * @throws Exception 套接字模拟调用或会话清理失败
     */
    @Test void responseAfterPgEpochOrCredentialChangesCannotReturnProbeSuccess() throws Exception {
        var control = mock(AgentControlClient.class); var routes = mock(RouteLeaseRepository.class);
        var connections = connections(control, routes); var socket = socket("pending-probe");
        var authentication = authentication(1); var json = new ObjectMapper();
        when(control.valid(any(), anyString())).thenReturn(true, true, true, false);
        when(routes.register(any())).thenReturn(true); when(routes.isCurrent(any())).thenReturn(true);
        doAnswer(invocation -> {
            var outgoing = json.readTree(((TextMessage) invocation.getArgument(0)).getPayload());
            if (!"PROBE_REQUEST".equals(outgoing.path("type").asText())) return null;
            var payload = json.createObjectNode().put("nonce", "probe-nonce").put("platform", "windows-amd64")
                    .put("hostname", "host").put("agentVersion", "0.1.0");
            payload.putArray("capabilities").add("BASIC_INFO").add("HEARTBEAT");
            var response = new AgentEnvelope(1, "response-1", "9007199254740993", 1, 1, outgoing.path("messageId").asText(),
                    "PROBE_RESPONSE", Instant.now().toString(), payload);
            connections.receive("pending-probe", response, json.writeValueAsString(response));
            return null;
        }).when(socket).sendMessage(any());
        try {
            connections.open(socket, authentication);
            assertEquals("AGENT_OFFLINE", assertThrows(ApiException.class, () -> connections.probe(authentication.route(), "probe-nonce")).code());
        } finally { connections.close(); }
    }

    /**
     * 组装使用模拟控制面及路由仓库的连接管理夹具。
     *
     * @param control 调用控制面探针内部身份及连接接口的客户端
     * @param routes 提供共享连接路由与原子租约操作的仓库
     * @return 使用独立指标表和模拟依赖的连接管理夹具，调用方负责关闭
     */
    private static AgentConnections connections(AgentControlClient control, RouteLeaseRepository routes) {
        return new AgentConnections(control, routes, new ObjectMapper(), new GatewayMetrics(new SimpleMeterRegistry()),
                mock(io.lisops.agentgateway.task.TaskReportRelay.class));
    }
    /**
     * 生成指定代次和独立连接标识的已认证上下文。
     *
     * @param epoch 本例控制面分配的连接代次
     * @return 使用指定代次和随机连接标识的已认证上下文夹具
     */
    private static AuthenticatedConnection authentication(long epoch) {
        return new AuthenticatedConnection(new AgentRoute("9007199254740993", "gateway-a", UUID.randomUUID().toString(),
                Long.toString(epoch), Instant.now().plusSeconds(30).toString(), "A".repeat(43)), "credential");
    }
    /**
     * 生成具有指定标识且初始打开的模拟套接字。
     *
     * @param id 本例模拟套接字使用的独立标识
     * @return 具有指定标识且初始打开的模拟套接字
     */
    private static WebSocketSession socket(String id) {
        var socket = mock(WebSocketSession.class); when(socket.getId()).thenReturn(id); when(socket.isOpen()).thenReturn(true);
        return socket;
    }
}
