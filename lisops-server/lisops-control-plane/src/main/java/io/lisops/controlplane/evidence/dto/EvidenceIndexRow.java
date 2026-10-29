package io.lisops.controlplane.evidence.dto;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.EvidenceTypes.Type;
import java.time.Instant;
import java.util.UUID;

/**
 * 证据索引持久化投影，正文仍存放在对象存储。
 *
 * @param id 证据标识
 * @param hostId 来源主机
 * @param agentId 来源探针
 * @param connectionEpoch 原连接代际
 * @param correlationId 采集关联
 * @param evidenceType 证据类型
 * @param source 采集来源
 * @param sha256 正文摘要
 * @param objectSize 正文大小
 * @param collectedAt 采集时刻
 * @param receivedAt 接收时刻
 * @param expiresAt 到期时刻
 * @param windowStart 可空窗口起点
 * @param windowEnd 可空窗口终点
 * @param truncated 截断事实
 * @param quality 质量标志
 * @param objectKey 内部对象键
 */
public record EvidenceIndexRow(EntityId id, EntityId hostId, EntityId agentId, long connectionEpoch, UUID correlationId, Type evidenceType, String source, String sha256, int objectSize, Instant collectedAt, Instant receivedAt, Instant expiresAt, Instant windowStart, Instant windowEnd, boolean truncated, String[] quality, String objectKey) {}
