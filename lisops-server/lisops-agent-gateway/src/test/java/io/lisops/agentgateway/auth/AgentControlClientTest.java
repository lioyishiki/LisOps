package io.lisops.agentgateway.auth;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.agentgateway.connection.AgentRoute;
import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.registry.ServiceRegistry;
import io.lisops.foundation.remote.AgentRemoteApis;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.http.HttpStatus;

/** 验证归属转发直接使用 Spring 发现地址，同时保留精确实例选择及安全不可用合同。 */
class AgentControlClientTest {
    private final ServiceRegistry registry = mock(ServiceRegistry.class);
    private final AgentRemoteApis.Control control = mock(AgentRemoteApis.Control.class);
    private final AgentRemoteApis.Metrics metrics = mock(AgentRemoteApis.Metrics.class);
    private final AgentRemoteApis.OwnerProbe probes = mock(AgentRemoteApis.OwnerProbe.class);
    private final AgentRemoteApis.OwnerEvidence evidence = mock(AgentRemoteApis.OwnerEvidence.class);
    private final AgentControlClient client = new AgentControlClient(registry,
            new AgentServiceProperties("A".repeat(32), true), control, metrics, probes, evidence);
    private final AgentRoute owner = new AgentRoute("9007199254740993", "gateway-owner", "connection", "1",
            "2026-10-30T10:00:00Z", "generation");

    /** 只按项目实例元数据选择归属，并将官方实例的地址传入两个精确目标 Feign 接口。 */
    @Test
    void forwardsOnlyToGatewayMatchingOwnerMetadata() {
        var unrelated = new DefaultServiceInstance("gateway-owner", "service", "127.0.0.1", 9758, false,
                Map.of("instanceId", "other"));
        var selected = new DefaultServiceInstance("nacos-registration", "service", "127.0.0.1", 9759, false,
                Map.of("instanceId", owner.gatewayId()));
        when(registry.instances("agent-gateway")).thenReturn(List.of(unrelated, selected));
        URI endpoint = URI.create("http://127.0.0.1:9759");
        Object request = Map.of("connectionId", "connection");
        var reply = new ObjectMapper().createObjectNode().put("accepted", true);
        when(probes.probe(endpoint, request)).thenReturn(reply);
        when(evidence.collect(endpoint, request)).thenReturn(reply);

        assertSame(reply, client.remoteProbe(owner, request));
        assertSame(reply, client.remoteEvidence(owner, request));
        verify(probes).probe(endpoint, request);
        verify(evidence).collect(endpoint, request);
        verifyNoInteractions(control, metrics);
    }

    /** 精确归属不存在或发现失败时均保持原 503，不得改投其它网关或发出远程请求。 */
    @Test
    void preservesUnavailableContractForMissingOwnerAndDiscoveryFailure() {
        when(registry.instances("agent-gateway")).thenReturn(List.of());
        assertUnavailable(assertThrows(ApiException.class, () -> client.remoteProbe(owner, Map.of())));
        assertUnavailable(assertThrows(ApiException.class, () -> client.remoteEvidence(owner, Map.of())));

        when(registry.instances("agent-gateway")).thenThrow(new IllegalStateException("DISCOVERY_UNAVAILABLE"));
        assertUnavailable(assertThrows(ApiException.class, () -> client.remoteProbe(owner, Map.of())));
        assertUnavailable(assertThrows(ApiException.class, () -> client.remoteEvidence(owner, Map.of())));
        verifyNoInteractions(probes, evidence, control, metrics);
    }

    /**
     * 核对归属转发已公开的固定错误，不允许发现实现改变上层业务合同。
     *
     * @param failure 归属查找失败后捕获的业务异常
     */
    private static void assertUnavailable(ApiException failure) {
        assertEquals("AGENT_CONTROL_UNAVAILABLE", failure.code());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, failure.status());
    }
}
