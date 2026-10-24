package io.lisops.controlplane.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lisops.foundation.security.BrowserSecurityProperties;
import io.lisops.foundation.security.TrustedRecovery;
import java.nio.file.Files;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Set;

final class RecoveryHistory {
    private RecoveryHistory() {}

    static History advance(BrowserSecurityProperties properties, TrustedRecovery.Snapshot previous, JsonNode candidate) throws Exception {
        Set<String> manifestIds = new LinkedHashSet<>();
        Set<String> generations = new LinkedHashSet<>();
        if (previous != null) read(properties, previous, manifestIds, generations);
        String id = RecoveryManifest.text(candidate, "manifestId");
        String generation = RecoveryManifest.text(candidate, "recoveryGeneration");
        if (!manifestIds.add(id) || manifestIds.size() > 4096) throw new IllegalArgumentException("Recovery nonce was reused or ledger capacity was reached");
        boolean openingCurrent = previous != null && candidate.path("businessOpen").booleanValue()
                && generation.equals(previous.current().generation());
        if (!openingCurrent && !generations.add(generation)) throw new IllegalArgumentException("Recovery generation was reused");
        return new History(manifestIds, generations);
    }

    private static void read(BrowserSecurityProperties properties, TrustedRecovery.Snapshot previous,
                             Set<String> manifests, Set<String> generations) throws Exception {
        JsonNode envelope = RecoverySigning.JSON.readTree(Files.readAllBytes(properties.recoveryDirectory().resolve("ledger.json")));
        JsonNode ledger = RecoverySigning.JSON.readTree(Base64.getUrlDecoder().decode(RecoveryManifest.text(envelope, "payload")));
        copyStrings(ledger.path("usedManifestIds"), manifests);
        copyStrings(ledger.path("usedGenerations"), generations);
        if (!manifests.contains(RecoveryManifest.text(previous.manifest(), "manifestId"))
                || !generations.contains(previous.current().generation())) throw new IllegalArgumentException("Recovery history is incomplete");
    }

    private static void copyStrings(JsonNode array, Set<String> destination) {
        if (!array.isArray() || array.size() > 4096) throw new IllegalArgumentException("Recovery history is invalid");
        for (JsonNode element : array) {
            if (!element.isTextual() || !destination.add(element.textValue())) throw new IllegalArgumentException("Recovery history is invalid");
        }
    }

    record History(Set<String> manifestIds, Set<String> generations) {
        void appendTo(ObjectNode ledger) {
            var ids = ledger.putArray("usedManifestIds");
            manifestIds.forEach(ids::add);
            var tokens = ledger.putArray("usedGenerations");
            generations.forEach(tokens::add);
        }
    }
}
