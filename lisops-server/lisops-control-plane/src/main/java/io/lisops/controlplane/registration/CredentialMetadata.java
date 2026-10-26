package io.lisops.controlplane.registration;

import java.time.Instant;
import java.util.UUID;

public record CredentialMetadata(UUID id, UUID hostId, String status, UUID issuedBy,
                                 Instant issuedAt, Instant expiresAt, Instant consumedAt, Instant revokedAt) {}
