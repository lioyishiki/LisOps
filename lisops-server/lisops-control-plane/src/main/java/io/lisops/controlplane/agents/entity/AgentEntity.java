package io.lisops.controlplane.agents.entity;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.dto.AgentTypes;
import java.time.Instant;

/**
 * 映射认证及公开视图实际读取的探针列，数据库原生数组使用框架已有处理器。
 *
 * @param id 探针标识
 * @param hostId 所属主机
 * @param name 探针名称
 * @param platform 操作系统
 * @param capabilities 平台有效能力
 * @param status 生命周期状态
 * @param lastValidHeartbeatAt 最近有效心跳时间
 * @param connectionEpoch 当前连接代际
 * @param disconnectReason 固定离线原因
 * @param createdAt 创建时间
 * @param revokedAt 撤销时间
 * @param secretDigest 凭据摘要，不得写入日志
 * @param recoveryGeneration 恢复代际
 * @param credentialVersion 当前凭据版本
 * @param gatewayId 当前网关实例
 * @param connectionId 当前具体连接
 * @param connectionCredentialVersion 建连时的凭据版本，尚未建连时为 null
 */
public record AgentEntity(EntityId id, EntityId hostId, String name, AgentTypes.Platform platform, String[] capabilities,
        AgentTypes.Status status, Instant lastValidHeartbeatAt, Long connectionEpoch, String disconnectReason,
        Instant createdAt, Instant revokedAt, String secretDigest, String recoveryGeneration, Long credentialVersion,
        String gatewayId, String connectionId, Long connectionCredentialVersion) {
    /**
     * 避免框架行映射实体的默认文本输出携带凭据摘要。
     * @return 仅含探针标识的脱敏文本
     */
    @Override public String toString() { return "AgentEntity[id=" + id + ",credentials=REDACTED]"; }
}
