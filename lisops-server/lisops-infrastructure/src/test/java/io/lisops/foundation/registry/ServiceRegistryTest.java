package io.lisops.foundation.registry;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.alibaba.cloud.nacos.NacosDiscoveryProperties;
import com.alibaba.cloud.nacos.NacosServiceManager;
import com.alibaba.nacos.api.naming.NamingService;
import io.lisops.foundation.config.RuntimeProperties;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;

/** 验证官方发现实例直接复用，同时保留角色、环境及当前实例可见性边界。 */
class ServiceRegistryTest {
    private final DiscoveryClient discovery = mock(DiscoveryClient.class);
    private final NacosServiceManager manager = mock(NacosServiceManager.class);
    private final NacosDiscoveryProperties properties = mock(NacosDiscoveryProperties.class);
    private final RuntimeProperties runtime = new RuntimeProperties("agent-gateway", "gateway-owner", "test", null, null, null);
    private final ServiceRegistry registry = new ServiceRegistry(runtime, discovery, manager, properties);

    /** 官方实例及列表保持原样，服务名只由当前环境和白名单角色组成。 */
    @Test
    void returnsOfficialInstancesInsideCurrentEnvironment() {
        List<ServiceInstance> instances = List.of(instance("gateway-owner"));
        when(discovery.getInstances("lisops-test-agent-gateway")).thenReturn(instances);

        assertSame(instances, registry.instances("agent-gateway"));
        assertSame(instances.getFirst(), registry.instances("agent-gateway").getFirst());
        verify(discovery, times(2)).getInstances("lisops-test-agent-gateway");
        verifyNoInteractions(manager);
    }

    /** 非白名单角色必须在调用外部发现前拒绝，避免调用方跨服务名或环境查询。 */
    @Test
    void rejectsUnknownRolesBeforeDiscovery() {
        for (String role : List.of("", "../control-plane", "lisops-other-control-plane")) {
            assertThrows(IllegalArgumentException.class, () -> registry.instances(role));
        }
        verifyNoInteractions(discovery);
    }

    /** 底层发现异常不得泄漏厂商类型或细节，诊断入口继续使用通用内部错误映射。 */
    @Test
    void mapsDiscoveryFailureToFixedSafeException() {
        when(discovery.getInstances("lisops-test-control-plane"))
                .thenThrow(new IllegalArgumentException("private discovery details"));

        var failure = assertThrows(IllegalStateException.class, () -> registry.instances("control-plane"));
        assertEquals("DISCOVERY_UNAVAILABLE", failure.getMessage());
        assertNull(failure.getCause());
    }

    /** 连接正常只代表第一层健康，必须发现元数据属于当前实例才能报告注册可用。 */
    @Test
    void requiresConnectedClientAndVisibleCurrentInstance() {
        NamingService naming = mock(NamingService.class);
        Properties connection = new Properties();
        when(properties.getNacosProperties()).thenReturn(connection);
        when(manager.getNamingService(connection)).thenReturn(naming);
        when(naming.getServerStatus()).thenReturn("DOWN");
        assertFalse(registry.available());
        verifyNoInteractions(discovery);

        when(naming.getServerStatus()).thenReturn("UP");
        when(discovery.getInstances("lisops-test-agent-gateway")).thenReturn(List.of());
        assertFalse(registry.available());
        when(discovery.getInstances("lisops-test-agent-gateway")).thenReturn(List.of(instance("other")));
        assertFalse(registry.available());
        when(discovery.getInstances("lisops-test-agent-gateway")).thenReturn(List.of(instance("gateway-owner")));
        assertTrue(registry.available());
        assertEquals("NONE", registry.failureCode());

        when(discovery.getInstances("lisops-test-agent-gateway")).thenThrow(new IllegalStateException("unavailable"));
        assertFalse(registry.available());
        assertEquals("GRPC_UNAVAILABLE", registry.failureCode());
    }

    /**
     * 构造注册标识与项目实例元数据不同的官方实例，防止误把底层注册标识当作归属身份。
     *
     * @param instanceId 项目在元数据登记的实例标识
     * @return 带固定回环地址的 Spring 官方服务实例
     */
    private static ServiceInstance instance(String instanceId) {
        return new DefaultServiceInstance("nacos-registration", "lisops-test-agent-gateway", "127.0.0.1", 9759,
                false, Map.of("instanceId", instanceId));
    }
}
