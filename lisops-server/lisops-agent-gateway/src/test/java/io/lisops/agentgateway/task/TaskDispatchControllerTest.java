package io.lisops.agentgateway.task;

import static io.lisops.agentgateway.task.TaskTestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lisops.agentgateway.connection.AgentConnections;
import io.lisops.agentgateway.connection.AgentRoute;
import io.lisops.agentgateway.connection.RouteLeaseRepository;
import io.lisops.agentgateway.http.AgentBoundaryFilter;
import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** 验证跨网关派发只采用共享路由，转发后不追随新的连接归属。 */
class TaskDispatchControllerTest {
    private final AgentConnections connections = mock(AgentConnections.class);
    private final RouteLeaseRepository routes = mock(RouteLeaseRepository.class);
    private final TaskControlClient remote = mock(TaskControlClient.class);
    private final TaskDispatchController controller = new TaskDispatchController(connections, routes, remote,
            new RuntimeProperties("agent-gateway", "gateway-a", "test", null, null, null));
    private ObjectNode claim;

    /**
     * 使用真实派发样例建立领取结果，缺省路由指向当前实例。
     * @throws Exception 样例读取失败
     */
    @BeforeEach void prepare() throws Exception {
        claim = claim(); when(routes.current(AGENT_ID)).thenReturn(route("gateway-a"));
    }

    /**
     * 首跳必须保留权威领取结果，并从共享路由补全远端连接栅栏。
     * @throws Exception 派发夹具生成失败
     */
    @Test void remoteDispatchUsesOnlySharedOwnerAndOriginalClaim() throws Exception {
        var owner = route("gateway-b"); when(routes.current(AGENT_ID)).thenReturn(owner);
        var sent = JSON.createObjectNode().put("sent", true);
        when(remote.forward(eq(owner), any())).thenReturn(sent);
        assertSame(sent, controller.dispatch(claim));
        var forwarded = ArgumentCaptor.forClass(Object.class); verify(remote).forward(eq(owner), forwarded.capture());
        var body = JSON.valueToTree(forwarded.getValue());
        assertEquals(claim, body.path("claim")); assertEquals(owner.connectionId(), body.path("connectionId").textValue());
        assertEquals(owner.epoch(), body.path("epoch").textValue());
        assertEquals(owner.recoveryGeneration(), body.path("recoveryGeneration").textValue());
        assertEquals(4, body.size()); verifyNoInteractions(connections);
    }

    /**
     * 精确连接栅栏有效时才调用本地连接，不向第二个网关重试。
     * @throws Exception 派发夹具生成失败
     */
    @Test void matchingForwardedClaimIsDeliveredToExactLocalRoute() throws Exception {
        var owner = route("gateway-a"); when(routes.current(AGENT_ID)).thenReturn(owner);
        var sent = JSON.createObjectNode().put("sent", true);
        when(connections.dispatchTask(owner, claim)).thenReturn(sent);
        assertSame(sent, controller.local(forwarded(owner)));
        verify(connections).dispatchTask(owner, claim); verifyNoInteractions(remote);
    }

    /**
     * 不允许转发方换连接、换代次、换恢复代际或把请求改投新的 owner。
     * @param mismatch 故意改变的连接栅栏
     * @throws Exception 派发夹具生成失败
     */
    @ParameterizedTest @ValueSource(strings = {"connectionId", "epoch", "recoveryGeneration", "owner"})
    void forwardedClaimCannotFollowChangedConnection(String mismatch) throws Exception {
        var owner = route("gateway-a"); when(routes.current(AGENT_ID)).thenReturn(owner);
        var forwarded = forwarded(owner);
        if ("owner".equals(mismatch)) when(routes.current(AGENT_ID)).thenReturn(route("gateway-b"));
        else forwarded.put(mismatch, "different");
        assertEquals("AGENT_OFFLINE", assertThrows(ApiException.class, () -> controller.local(forwarded)).code());
        verifyNoInteractions(connections, remote);
    }

    /**
     * 原领取绑定的代次或恢复代际过时，即使能够查到新路由也不能发送。
     * @param mismatch 已失效的权威领取栅栏
     * @throws Exception 派发夹具生成失败
     */
    @ParameterizedTest @ValueSource(strings = {"epoch", "generation", "offline"})
    void originalClaimMustStillMatchCurrentRoute(String mismatch) throws Exception {
        switch (mismatch) {
            case "epoch" -> claim.put("connectionEpoch", 2);
            case "generation" -> ((ObjectNode) claim.path("dispatch")).put("recoveryGeneration", "h".repeat(43));
            default -> when(routes.current(AGENT_ID)).thenReturn(null);
        }
        assertEquals("AGENT_OFFLINE", assertThrows(ApiException.class, () -> controller.dispatch(claim)).code());
        verifyNoInteractions(connections, remote);
    }

    /**
     * 调用者不得通过额外字段注入目标 owner 或绕过冻结的转发合同。
     * @throws Exception 派发夹具生成失败
     */
    @Test void extraRoutingFieldsAreRejectedAtBothDispatchBoundaries() throws Exception {
        claim.put("gatewayId", "attacker-selected-owner");
        assertEquals("INVALID_ARGUMENT", assertThrows(ApiException.class, () -> controller.dispatch(claim)).code());
        claim.remove("gatewayId"); var forwarded = forwarded(route("gateway-a")); forwarded.put("gatewayId", "other");
        assertEquals("INVALID_ARGUMENT", assertThrows(ApiException.class, () -> controller.local(forwarded)).code());
        verifyNoInteractions(connections, remote);
    }

    /**
     * 两个新增 URL 必须经过机器过滤器，浏览器来源和缺失内部身份均不得进入业务。
     * @param path 待验证的任务派发入口
     * @throws Exception Servlet 过滤链执行失败
     */
    @ParameterizedTest @ValueSource(strings = {"/internal/agent/v1/tasks/dispatch", "/internal/agent/v1/tasks/dispatch/local"})
    void taskDispatchPathsRequireTrustedMachineIdentity(String path) throws Exception {
        var token = "T".repeat(43);
        var filter = new AgentBoundaryFilter(new AgentServiceProperties(token, false), (request, response, handler, failure) -> {
            response.setStatus(((ApiException) failure).status().value()); return null;
        });
        var request = new MockHttpServletRequest("POST", path); request.setSecure(true);
        var response = new MockHttpServletResponse(); var reached = new AtomicBoolean();
        filter.doFilter(request, response, (incoming, outgoing) -> reached.set(true));
        assertEquals(403, response.getStatus()); assertFalse(reached.get());
        request.addHeader("X-Lisops-Agent-Service-Token", token); request.addHeader("Origin", "https://browser.example.test");
        filter.doFilter(request, new MockHttpServletResponse(), (incoming, outgoing) -> reached.set(true));
        assertFalse(reached.get()); request.removeHeader("Origin");
        filter.doFilter(request, new MockHttpServletResponse(), (incoming, outgoing) -> reached.set(true));
        assertTrue(reached.get());
    }

    /**
     * 保留首跳选择的连接身份，不从新路由重建转发结果。
     * @param owner 首跳已确认的精确共享路由
     * @return 只带原领取与三个连接栅栏的转发对象
     */
    private ObjectNode forwarded(AgentRoute owner) {
        var forwarded = JSON.createObjectNode().put("connectionId", owner.connectionId()).put("epoch", owner.epoch())
                .put("recoveryGeneration", owner.recoveryGeneration());
        forwarded.set("claim", claim); return forwarded;
    }
}
