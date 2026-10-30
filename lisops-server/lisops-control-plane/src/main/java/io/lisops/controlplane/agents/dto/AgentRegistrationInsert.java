package io.lisops.controlplane.agents.dto;

import io.lisops.contracts.EntityId;

/**
 * 承载条件注册 SQL 实际需要的字段，不向映射层传递引导令牌。
 * @param id 新探针标识
 * @param hostId 已绑定主机
 * @param bindingId 已消费注册绑定
 * @param name 已规范化名称
 * @param platform 操作系统
 * @param capabilities 有效能力文本
 * @param declaredCapabilities 声明能力文本
 * @param secretDigest 凭据摘要
 * @param recoveryGeneration 当前恢复代际
 */
public record AgentRegistrationInsert(EntityId id, EntityId hostId, EntityId bindingId, String name, AgentTypes.Platform platform,
        String capabilities, String declaredCapabilities, String secretDigest, String recoveryGeneration) {
    /**
     * 防止条件写入参数的默认日志文本包含凭据摘要。
     * @return 只包含标识的脱敏文本
     */
    @Override public String toString() { return "AgentRegistrationInsert[id=" + id + ",credentials=REDACTED]"; }
}
