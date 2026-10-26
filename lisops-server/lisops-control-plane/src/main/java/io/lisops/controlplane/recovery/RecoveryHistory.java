package io.lisops.controlplane.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lisops.foundation.security.BrowserSecurityProperties;
import io.lisops.foundation.security.TrustedRecovery;
import java.nio.file.Files;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Set;

/** 维护已使用的恢复清单标识与代际历史，拒绝重放和历史截断。 */
final class RecoveryHistory {
    /** 禁止实例化只提供静态规则与类型定义的工具容器。 */
    private RecoveryHistory() {}

    /** 沿已有可信历史追加清单标识和新代际，开放当前代际时仅允许复用该代际。 */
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

    /** 读取已由快照验证的签名账本，并要求历史包含当前清单与代际。 */
    private static void read(BrowserSecurityProperties properties, TrustedRecovery.Snapshot previous,
                             Set<String> manifests, Set<String> generations) throws Exception {
        JsonNode envelope = RecoverySigning.JSON.readTree(Files.readAllBytes(properties.recoveryDirectory().resolve("ledger.json")));
        JsonNode ledger = RecoverySigning.JSON.readTree(Base64.getUrlDecoder().decode(RecoveryManifest.text(envelope, "payload")));
        copyStrings(ledger.path("usedManifestIds"), manifests);
        copyStrings(ledger.path("usedGenerations"), generations);
        if (!manifests.contains(RecoveryManifest.text(previous.manifest(), "manifestId"))
                || !generations.contains(previous.current().generation())) throw new IllegalArgumentException("Recovery history is incomplete");
    }

    /** 复制有界且不重复的历史字符串集合，拒绝损坏或截断的历史结构。 */
    private static void copyStrings(JsonNode array, Set<String> destination) {
        if (!array.isArray() || array.size() > 4096) throw new IllegalArgumentException("Recovery history is invalid");
        for (JsonNode element : array) {
            if (!element.isTextual() || !destination.add(element.textValue())) throw new IllegalArgumentException("Recovery history is invalid");
        }
    }

    /** 承载去重后的已使用清单标识与恢复代际历史。 */
    record History(Set<String> manifestIds, Set<String> generations) {
        /** 将已使用清单标识和恢复代际写入待签署账本。 */
        void appendTo(ObjectNode ledger) {
            var ids = ledger.putArray("usedManifestIds");
            manifestIds.forEach(ids::add);
            var tokens = ledger.putArray("usedGenerations");
            generations.forEach(tokens::add);
        }
    }
}
