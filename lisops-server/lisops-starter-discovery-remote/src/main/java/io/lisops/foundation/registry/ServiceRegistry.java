package io.lisops.foundation.registry;

import com.alibaba.cloud.nacos.NacosDiscoveryProperties;
import com.alibaba.cloud.nacos.NacosServiceManager;
import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.naming.pojo.Instance;
import io.lisops.foundation.config.RuntimeProperties;
import java.util.List;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.stereotype.Component;

/** 适配官方 Nacos 发现结果与项目角色白名单；注册和注销由官方生命周期管理。 */
@Component
public class ServiceRegistry {
    private final RuntimeProperties runtime;
    private final DiscoveryClient discovery;
    private final NacosServiceManager manager;
    private final NacosDiscoveryProperties properties;

    /**
     * 注入官方发现及客户端管理，不自行创建或关闭第二个 Nacos 客户端。
     *
     * @param runtime 当前服务角色、实例标识及环境命名空间
     * @param discovery Spring 管理的官方服务发现入口
     * @param manager 官方 Nacos 客户端管理器，生命周期仍由容器负责
     * @param properties 当前实例的 Nacos 注册与连接配置
     */
    public ServiceRegistry(RuntimeProperties runtime, DiscoveryClient discovery,
                           NacosServiceManager manager, NacosDiscoveryProperties properties) {
        this.runtime = runtime;
        this.discovery = discovery;
        this.manager = manager;
        this.properties = properties;
    }

    /**
     * 按当前环境发现允许的服务角色，保留现有调用者使用的实例合同。
     *
     * @param role 白名单中的服务角色，不包含项目及环境前缀
     * @return 当前发现的实例地址与元数据；没有实例时为空列表
     * @throws IllegalArgumentException 服务角色不在允许的白名单内
     * @throws NacosException 官方发现查询失败，已映射为固定不可用错误
     */
    public List<Instance> instances(String role) throws NacosException {
        if (!List.of("api-gateway", "control-plane", "agent-gateway", "task-worker").contains(role))
            throw new IllegalArgumentException("role invalid");
        try {
            return discovery.getInstances("lisops-" + runtime.environment() + "-" + role).stream().map(candidate -> {
                Instance instance = new Instance();
                instance.setIp(candidate.getHost());
                instance.setPort(candidate.getPort());
                instance.setMetadata(candidate.getMetadata());
                return instance;
            }).toList();
        } catch (RuntimeException failure) {
            throw new NacosException(500, "DISCOVERY_UNAVAILABLE");
        }
    }

    /**
     * 同时核验官方客户端连接与当前实例可见性，避免把连接成功当作注册成功。
     *
     * @return 官方客户端已连接且当前实例在发现结果中可见时为 true；实例查询失败时为 false
     */
    public boolean available() {
        if (!"UP".equals(manager.getNamingService(properties.getNacosProperties()).getServerStatus())) return false;
        try {
            return instances(runtime.role()).stream().anyMatch(candidate ->
                    runtime.instanceId().equals(candidate.getMetadata().get("instanceId")));
        } catch (NacosException unavailable) { return false; }
    }

    /**
     * 提供固定安全故障类别，不公开发现地址或认证信息。
     *
     * @return 注册发现正常时为 NONE，否则为固定 GRPC_UNAVAILABLE 类别
     */
    public String failureCode() { return available() ? "NONE" : "GRPC_UNAVAILABLE"; }
}
