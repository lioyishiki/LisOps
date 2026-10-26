package io.lisops.controlplane.registration;

import java.time.Instant;
import java.util.UUID;

/** 只公开注册凭证的生命周期元数据，不包含明文或摘要。 */
public record CredentialMetadata(UUID id, UUID hostId, String status, UUID issuedBy,
                                 Instant issuedAt, Instant expiresAt, Instant consumedAt, Instant revokedAt) {}
