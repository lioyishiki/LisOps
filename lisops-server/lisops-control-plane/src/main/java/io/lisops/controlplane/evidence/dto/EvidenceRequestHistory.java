package io.lisops.controlplane.evidence.dto;

import io.lisops.contracts.EntityId;
import java.time.Instant;
import java.util.UUID;

/**
 * 分离采集请求历史的实体主键和用于回执关联的随机身份。
 * @param id 历史记录的官方雪花主键
 * @param correlationId 当前请求的随机关联
 * @param userId 发起采集的用户
 * @param hostId 采集目标主机
 * @param requestedAt 服务器授权时刻
 */
public record EvidenceRequestHistory(EntityId id, UUID correlationId, EntityId userId, EntityId hostId,
        Instant requestedAt) {}
