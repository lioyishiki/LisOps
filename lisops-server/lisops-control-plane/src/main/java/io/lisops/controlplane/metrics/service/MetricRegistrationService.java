package io.lisops.controlplane.metrics.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.metrics.dto.MetricRegistrationTypes;
import java.util.List;

/** 定义浏览器指标映射与预算用例，主机资源授权由服务协调。 */
public interface MetricRegistrationService {
    /**
     * 先校验主机资源范围，再查询绑定探针批准映射。
     * @param hostId 目标主机
     * @param agentId 明确探针
     * @return 当前批准映射
     */
    List<MetricRegistrationTypes.Registration> registrations(EntityId hostId,EntityId agentId);
    /**
     * 先校验主机资源范围，再登记固定映射。
     * @param hostId 目标主机
     * @param body 需要严格解码的登记正文
     * @return 新建映射或内容相同的已有映射
     */
    MetricRegistrationTypes.Registration register(EntityId hostId,byte[] body);
    /**
     * 按原顺序校验主机资源与探针绑定，再读取预算。
     * @param hostId 目标主机
     * @param agentId 明确探针
     * @return 当前基数和未决预算
     */
    MetricRegistrationTypes.Budget budget(EntityId hostId,EntityId agentId);
}
