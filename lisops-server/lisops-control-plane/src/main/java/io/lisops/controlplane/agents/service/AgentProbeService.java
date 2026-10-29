package io.lisops.controlplane.agents.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.dto.AgentTypes;

/** 定义有界探测与交付前身份复核的用例合同。 */
public interface AgentProbeService {
    /**
     * 探测前后核对主机权限和当前连接代际，避免交付迟到或旧连接响应。
     * @param id 目标探针标识
     * @return 通过随机挑战与当前连接复核的基础信息
     * @throws io.lisops.foundation.http.ApiException 探针离线、授权失效或连接已经变化
     */
    AgentTypes.Probe probe(EntityId id);
}
