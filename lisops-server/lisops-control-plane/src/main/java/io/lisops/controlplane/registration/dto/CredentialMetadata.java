package io.lisops.controlplane.registration.dto;

import io.lisops.contracts.EntityId;
import java.time.Instant;

/**
 * 只公开注册凭证的生命周期元数据，不包含明文或摘要。
 *
 * @param id 目标一次性注册凭证标识
 * @param hostId 目标主机资产的唯一标识
 * @param status 需要记录或展示的探针在线生命周期状态
 * @param issuedBy 签发注册凭证的用户标识，消费时会重查其权限
 * @param issuedAt 凭证签发时刻
 * @param expiresAt 凭证到期时刻，到达该时刻即不可再消费
 * @param consumedAt 凭证消费时刻；尚未消费时为 null
 * @param revokedAt 身份或凭证被撤销的时刻；尚未撤销时为 null
 */
public record CredentialMetadata(EntityId id, EntityId hostId, String status, EntityId issuedBy,
                                 Instant issuedAt, Instant expiresAt, Instant consumedAt, Instant revokedAt) {}
