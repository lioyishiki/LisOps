package io.lisops.controlplane.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.foundation.security.SecuritySecrets;
import io.lisops.foundation.security.TrustedRecovery;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

final class RecoveryManifest {
    private RecoveryManifest() {}

    static void validate(JsonNode candidate, TrustedRecovery.Snapshot previous, Clock clock) {
        validateIdentity(candidate);
        validateWindow(candidate, clock);
        validateAttestations(candidate);
        validateRecoveryFences(candidate,previous);
        RecoveryProofs.parse(candidate);
        if (previous == null && (!candidate.path("accounts").isEmpty() || !candidate.path("roles").isEmpty()
                || !candidate.path("hostGrants").isEmpty())) invalid();
        validateChain(candidate, previous);
    }

    private static void validateRecoveryFences(JsonNode candidate,TrustedRecovery.Snapshot previous) {
        if (previous==null || candidate.path("businessOpen").booleanValue()) return;
        for (String field:new String[]{"trafficClosed","writersFenced","highWaterIndependent","epochCoverageComplete"}) {
            if (!candidate.path(field).isBoolean() || !candidate.path(field).booleanValue()) invalid();
        }
    }

    private static void validateChain(JsonNode candidate, TrustedRecovery.Snapshot previous) {
        if (!candidate.path("revision").isIntegralNumber() || !candidate.path("revision").canConvertToLong()) invalid();
        long revision = candidate.path("revision").longValue();
        if (revision < 1 || previous != null && revision <= previous.current().revision()) invalid();
        String expected = previous == null ? "0".repeat(64) : previous.currentSha256();
        if (!SecuritySecrets.equal(expected, text(candidate, "previousManifestSha256"))) invalid();
        if (previous != null && text(previous.manifest(), "manifestId").equals(text(candidate, "manifestId"))) invalid();
    }

    private static void validateIdentity(JsonNode candidate) {
        if (!candidate.isObject() || !candidate.path("schemaVersion").isIntegralNumber()
                || !candidate.path("schemaVersion").canConvertToInt() || candidate.path("schemaVersion").intValue() != 1
                || !candidate.path("businessOpen").isBoolean()) invalid();
        String manifestId = text(candidate, "manifestId");
        if (!UUID.fromString(manifestId).toString().equals(manifestId)) invalid();
        String generation = text(candidate, "recoveryGeneration");
        if (!generation.matches("[A-Za-z0-9_-]{43}") || !Base64.getUrlEncoder().withoutPadding()
                .encodeToString(Base64.getUrlDecoder().decode(generation)).equals(generation)) invalid();
    }

    private static void validateWindow(JsonNode candidate, Clock clock) {
        Instant createdAt = Instant.parse(text(candidate, "createdAt"));
        Instant expiresAt = Instant.parse(text(candidate, "expiresAt"));
        Duration window = Duration.between(createdAt, expiresAt);
        Instant now = clock.instant();
        if (window.isNegative() || window.isZero() || window.compareTo(Duration.ofMinutes(5)) > 0
                || now.isBefore(createdAt) || !now.isBefore(expiresAt)) invalid();
    }

    private static void validateAttestations(JsonNode candidate) {
        for (String field : new String[]{"backupId", "databaseInstanceId", "epochCoverage", "operator", "reviewer", "signingKeyId"}) {
            if (text(candidate, field).length() > 128) invalid();
        }
        if (!text(candidate, "backupSha256").matches("[0-9a-f]{64}")
                || !candidate.path("epochHighWaterH").isIntegralNumber()
                || !candidate.path("epochHighWaterH").canConvertToLong() || candidate.path("epochHighWaterH").longValue() < 0
                || candidate.path("epochHighWaterH").longValue() >= 9007199254740991L
                || text(candidate, "operator").equals(text(candidate, "reviewer"))) invalid();
    }

    static String text(JsonNode document, String field) {
        JsonNode node = document.get(field);
        if (node == null || !node.isTextual() || node.textValue().isBlank()) {
            throw new IllegalArgumentException("Recovery manifest is missing required metadata");
        }
        return node.textValue();
    }

    private static void invalid() {
        throw new IllegalArgumentException("Recovery manifest integrity, freshness or scope is invalid");
    }
}
