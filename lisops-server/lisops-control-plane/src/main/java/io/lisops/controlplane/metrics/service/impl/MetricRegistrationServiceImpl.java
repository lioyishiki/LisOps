package io.lisops.controlplane.metrics.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.metrics.dto.MetricRegistrationTypes;
import io.lisops.controlplane.metrics.service.MetricDimensionRegistry;
import io.lisops.controlplane.metrics.service.MetricRegistrationService;
import io.lisops.controlplane.metrics.validation.MetricJson;
import java.util.List;
import org.springframework.stereotype.Service;

/** 将映射和预算读取的资源授权放在业务用例内，登记事务仍由原组件执行。 */
@Service("metricRegistrationService")
public class MetricRegistrationServiceImpl implements MetricRegistrationService {
    private final SecurityAccess access;
    private final MetricDimensionRegistry registry;
    private final MetricJson json;
    /**
     * 复用实时授权及唯一映射登记实现。
     * @param access 每次请求的主机资源范围
     * @param registry 有限映射和预算权威
     * @param json 统一严格请求解码入口
     */
    public MetricRegistrationServiceImpl(SecurityAccess access,MetricDimensionRegistry registry,MetricJson json) {
        this.access=access; this.registry=registry; this.json=json;
    }
    /**
     * 验证主机访问权后读取该主机与探针的已登记维度映射。
     *
     * {@inheritDoc}
     */
    @Override
    public List<MetricRegistrationTypes.Registration> registrations(EntityId hostId,EntityId agentId) {
        access.requireHost(hostId); return registry.registrations(hostId,agentId);
    }
    /**
     * 验证主机访问权并严格解码请求，复用映射登记组件的唯一性与预算事务。
     *
     * {@inheritDoc}
     */
    @Override
    public MetricRegistrationTypes.Registration register(EntityId hostId,byte[] body) {
        access.requireHost(hostId); return registry.register(hostId,json.read(body,MetricRegistrationTypes.Register.class));
    }
    /**
     * 验证主机访问范围及主机探针关联后读取当前有限维度预算。
     *
     * {@inheritDoc}
     */
    @Override
    public MetricRegistrationTypes.Budget budget(EntityId hostId,EntityId agentId) {
        access.requireHost(hostId); registry.registrations(hostId,agentId);
        return registry.budget(hostId,agentId);
    }
}
