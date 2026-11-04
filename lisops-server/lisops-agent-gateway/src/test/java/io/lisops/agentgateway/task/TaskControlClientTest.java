package io.lisops.agentgateway.task;

import static io.lisops.agentgateway.task.TaskTestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import feign.FeignException;
import io.lisops.agentgateway.auth.AgentControlClient;
import io.lisops.agentgateway.protocol.AgentEnvelope;
import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.registry.ServiceRegistry;
import io.lisops.foundation.remote.TaskRemoteApis;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.http.HttpStatus;

/** 验证官方远程客户端只采用实际认证身份和发现中心的精确归属实例。 */
class TaskControlClientTest {
    private final TaskRemoteApis.Control control = mock(TaskRemoteApis.Control.class);
    private final TaskRemoteApis.Owner owner = mock(TaskRemoteApis.Owner.class);
    private final AgentControlClient identity = mock(AgentControlClient.class);
    private final ServiceRegistry registry = mock(ServiceRegistry.class);
    private final TaskControlClient client = new TaskControlClient(control, owner, identity, registry,
            new AgentServiceProperties("T".repeat(43), false));
    private AgentEnvelope report;
    private ObjectNode authenticated;

    /**
     * 从真实报告和当前身份构建每例独立的上游响应。
     * @throws Exception 任务报告样例读取失败
     */
    @BeforeEach void prepare() throws Exception {
        report = incoming("task_result");
        authenticated = JSON.createObjectNode().put("agentId", AGENT_ID).put("hostId", HOST_ID)
                .put("recoveryGeneration", GENERATION).put("credentialVersion", 7);
        when(identity.authenticate(AGENT_ID, CREDENTIAL)).thenReturn(authenticated);
        when(identity.valid(any(), eq(CREDENTIAL))).thenReturn(true);
    }

    /** 实际凭据认证结果决定主机和凭据版本，原始报告只能提供类型化任务事实。 */
    @Test void reportUsesAuthenticatedIdentityAndCompleteOriginalConnection() {
        var original = route("gateway-a"); var receipt = receipt(report);
        when(control.report(any())).thenReturn(receipt);
        assertSame(receipt, client.report(original, CREDENTIAL, report));
        var submitted = ArgumentCaptor.forClass(Object.class); verify(control).report(submitted.capture());
        var request = JSON.valueToTree(submitted.getValue());
        assertEquals(9, request.size()); assertEquals(AGENT_ID, request.path("agentId").textValue());
        assertEquals(HOST_ID, request.path("hostId").textValue()); assertEquals(7, request.path("credentialVersion").intValue());
        assertEquals(1, request.path("connectionEpoch").intValue());
        assertEquals(original.connectionId(), request.path("connectionId").textValue());
        assertEquals(original.gatewayId(), request.path("gatewayId").textValue());
        assertEquals(GENERATION, request.path("recoveryGeneration").textValue());
        assertEquals(report.type(), request.path("type").textValue()); assertEquals(report.payload(), request.path("payload"));
        assertFalse(request.has("credential")); verify(identity).valid(original, CREDENTIAL);
    }

    /**
     * 认证结果串到其他探针、恢复代际变化或凭据失效都必须阻止事实提交。
     * @param mismatch 发生变化的可信身份条件
     */
    @ParameterizedTest @ValueSource(strings = {"agentId", "generation", "credential"})
    void reportRejectsChangedAuthenticatedIdentity(String mismatch) {
        var original = route("gateway-a");
        switch (mismatch) {
            case "agentId" -> authenticated.put("agentId", "9007199254740996");
            case "generation" -> authenticated.put("recoveryGeneration", "h".repeat(43));
            default -> when(identity.valid(original, CREDENTIAL)).thenReturn(false);
        }
        assertUnavailable(assertThrows(ApiException.class, () -> client.report(original, CREDENTIAL, report)));
        verifyNoInteractions(control, owner);
    }

    /** 发现结果中的注册 ID 不能冒充项目 owner 元数据，地址必须来自精确匹配实例。 */
    @Test void forwardingSelectsOwnerMetadataAndPreservesOriginalObject() {
        var original = route("gateway-b");
        var unrelated = new DefaultServiceInstance("gateway-b", "service", "unrelated.example.test", 9758, true,
                Map.of("instanceId", "gateway-other"));
        var selected = new DefaultServiceInstance("nacos-registration", "service", "owner.example.test", 9759, true,
                Map.of("instanceId", "gateway-b"));
        when(registry.instances("agent-gateway")).thenReturn(List.of(unrelated, selected));
        var forwarded = Map.of("connectionId", original.connectionId(), "epoch", original.epoch());
        var sent = JSON.createObjectNode().put("sent", true); var endpoint = URI.create("https://owner.example.test:9759");
        when(owner.dispatch(endpoint, forwarded)).thenReturn(sent);
        assertSame(sent, client.forward(original, forwarded)); verify(owner).dispatch(endpoint, forwarded);
        verifyNoInteractions(control, identity);
    }

    /**
     * 精确 owner 缺失或发现服务失败时不能自动改投任一健康网关。
     * @param failure 发现失败方式
     */
    @ParameterizedTest @ValueSource(strings = {"missing", "discovery"})
    void unavailableExactOwnerNeverFallsBackToAnotherGateway(String failure) {
        if ("discovery".equals(failure))
            when(registry.instances("agent-gateway")).thenThrow(new IllegalStateException("DISCOVERY_UNAVAILABLE"));
        else when(registry.instances("agent-gateway")).thenReturn(List.of(
                new DefaultServiceInstance("other", "service", "other.example.test", 9758, true, Map.of("instanceId", "other"))));
        assertUnavailable(assertThrows(ApiException.class, () -> client.forward(route("gateway-b"), Map.of())));
        verifyNoInteractions(owner, control, identity);
    }

    /** 官方 Feign 传输或解码失败应保留固定不可用语义，不暴露上游正文。 */
    @Test void feignReportFailurePreservesUnavailableContract() {
        when(control.report(any())).thenThrow(mock(FeignException.class));
        assertUnavailable(assertThrows(ApiException.class, () -> client.report(route("gateway-a"), CREDENTIAL, report)));
    }

    /**
     * 验证传输失败始终返回固定安全的可重试错误。
     * @param failure 客户端抛出的业务异常
     */
    private static void assertUnavailable(ApiException failure) {
        assertEquals("TASK_TRANSFER_UNAVAILABLE", failure.code()); assertEquals(HttpStatus.SERVICE_UNAVAILABLE, failure.status());
    }
}
