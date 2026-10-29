package io.lisops.controlplane.evidence.dto;

import io.lisops.controlplane.evidence.dto.EvidenceTypes.Authorization;
import io.lisops.controlplane.evidence.repository.EvidenceRepository.Stored;
import java.time.Instant;

/**
 * 封装预留写入字段，维持对象上传前的可回收意图。
 *
 * @param stored 证据索引及唯一对象键
 * @param authorization 可信授权快照
 * @param scope 序列化权限范围
 * @param quality 稳定排序质量标志
 * @param nextCleanupAt 预留清理到期时间
 */
public record EvidenceReservation(Stored stored, Authorization authorization, String scope, String quality, Instant nextCleanupAt) {}
