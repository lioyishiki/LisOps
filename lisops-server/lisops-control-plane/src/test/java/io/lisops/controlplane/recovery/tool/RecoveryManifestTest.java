package io.lisops.controlplane.recovery.tool;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lisops.foundation.security.BrowserSecurityProperties;
import io.lisops.foundation.security.SecuritySecrets;
import io.lisops.foundation.security.TrustedRecovery;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证恢复清单时效、严格数字类型、独立证明、历史防重放和签名发布。 */
class RecoveryManifestTest {
    private static final Instant NOW = Instant.parse("2026-10-25T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    @TempDir Path directory;

    /** 验证有效清单被接受，缺失元数据、过期、未来生效和非规范标识均拒绝。 */
    @Test void activationRequiresFreshCanonicalNonceAndStrictMonotonicMetadata() {
        ObjectNode valid = manifest();
        RecoveryManifest.validate(valid, null, CLOCK);
        for (String field : List.of("manifestId", "accounts", "roles", "backupSha256")) {
            ObjectNode missing = valid.deepCopy();
            missing.remove(field);
            assertThatThrownBy(() -> RecoveryManifest.validate(missing, null, CLOCK)).isInstanceOf(IllegalArgumentException.class);
        }
        ObjectNode expired = valid.deepCopy().put("expiresAt", NOW.toString());
        assertThatThrownBy(() -> RecoveryManifest.validate(expired, null, CLOCK)).isInstanceOf(IllegalArgumentException.class);
        ObjectNode future = valid.deepCopy().put("createdAt", NOW.plusMillis(1).toString());
        assertThatThrownBy(() -> RecoveryManifest.validate(future, null, CLOCK)).isInstanceOf(IllegalArgumentException.class);
        ObjectNode ambiguous = valid.deepCopy().put("manifestId", "1-1-1-1-1");
        assertThatThrownBy(() -> RecoveryManifest.validate(ambiguous, null, CLOCK)).isInstanceOf(IllegalArgumentException.class);
        ObjectNode floating = valid.deepCopy().put("revision", 1.5);
        assertThatThrownBy(() -> RecoveryManifest.validate(floating, null, CLOCK)).isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * 验证水位与 schema 只接受范围内整数，字符串、浮点和溢出值不能被转换后放行。
     *
     * @throws Exception 恢复测试材料的 JSON 编解码、签名或临时文件操作失败
     */
    @Test void epochAndSchemaVersionsRejectCoercibleOrOverflowingNumbers() throws Exception {
        ObjectNode valid = manifest();
        for (String encoded : List.of("\"0\"", "0.5", "-1", "9007199254740991", "9223372036854775807", "9223372036854775808", "null")) {
            ObjectNode changed = valid.deepCopy();
            changed.set("epochHighWaterH", RecoverySigning.JSON.readTree(encoded));
            assertThatThrownBy(() -> RecoveryManifest.validate(changed, null, CLOCK)).isInstanceOf(IllegalArgumentException.class);
        }
        for (String encoded : List.of("\"1\"", "1.5", "4294967297")) {
            ObjectNode changed = valid.deepCopy();
            changed.set("schemaVersion", RecoverySigning.JSON.readTree(encoded));
            assertThatThrownBy(() -> RecoveryManifest.validate(changed, null, CLOCK)).isInstanceOf(IllegalArgumentException.class);
        }
        RecoveryManifest.validate(valid.put("epochHighWaterH", 9007199254740990L), null, CLOCK);
    }

    /** 验证首次激活不论闸门状态都要求账户、角色与授权证明范围为空。 */
    @Test void initialActivationRequiresAnEmptyProofScopeWhetherClosedOrOpen() {
        for (boolean open : List.of(false, true)) {
            ObjectNode valid = manifest().put("businessOpen", open);
            RecoveryManifest.validate(valid, null, CLOCK);
            ObjectNode withRole = valid.deepCopy();
            withRole.withArray("roles").addObject().put("code", "READER").put("evidenceSha256", "a".repeat(64)).putArray("actions").add("host:read");
            assertThatThrownBy(() -> RecoveryManifest.validate(withRole, null, CLOCK)).isInstanceOf(IllegalArgumentException.class);
            ObjectNode withAccount = valid.deepCopy();
            withAccount.withArray("accounts").addObject().put("userId", UUID.randomUUID().toString()).put("enabled", true)
                    .put("evidenceSha256", "a".repeat(64)).putArray("roleCodes");
            assertThatThrownBy(() -> RecoveryManifest.validate(withAccount, null, CLOCK)).isInstanceOf(IllegalArgumentException.class);
            ObjectNode withGrant = valid.deepCopy();
            withGrant.withArray("hostGrants").addObject().put("grantId", UUID.randomUUID().toString())
                    .put("hostId", UUID.randomUUID().toString()).put("roleId", UUID.randomUUID().toString()).put("evidenceSha256", "a".repeat(64));
            assertThatThrownBy(() -> RecoveryManifest.validate(withGrant, null, CLOCK)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    /** 验证恢复备份必须显式声明全部独立停流与高水位覆盖证明。 */
    @Test void restoredBackupRequiresSignedIndependentFreezeCoverageBeforeFloorRepair() {
        var previousManifest=manifest();
        var previous=new TrustedRecovery.Snapshot(new TrustedRecovery.Current(previousManifest.path("recoveryGeneration").asText(),1),previousManifest,"a".repeat(64));
        var candidate=manifest().put("revision",2).put("previousManifestSha256","a".repeat(64));
        for (String field:List.of("trafficClosed","writersFenced","highWaterIndependent","epochCoverageComplete")) candidate.put(field,true);
        RecoveryManifest.validate(candidate,previous,CLOCK);
        for (String field:List.of("trafficClosed","writersFenced","highWaterIndependent","epochCoverageComplete")) {
            var missing=candidate.deepCopy();missing.remove(field);
            assertThatThrownBy(()->RecoveryManifest.validate(missing,previous,CLOCK)).isInstanceOf(IllegalArgumentException.class);
            var denied=candidate.deepCopy().put(field,false);
            assertThatThrownBy(()->RecoveryManifest.validate(denied,previous,CLOCK)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    /**
     * 构造真实签名历史，验证旧清单标识和旧代际不能重放。
     *
     * @throws Exception 恢复测试材料的 JSON 编解码、签名或临时文件操作失败
     */
    @Test void replayedNonceOrGenerationIsRejectedByRetainedHistory() throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var properties = properties(pair.getPublic().getEncoded());
        Path key = directory.resolve("private-key.fixture");
        Files.writeString(key, Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()));
        var signing = new RecoverySigning(key, properties.recoveryPublicKey());
        ObjectNode initial = manifest();
        byte[] current = signing.envelope(initial);
        ObjectNode ledger = RecoverySigning.JSON.createObjectNode();
        ledger.put("schemaVersion", 1).put("revision", 1).put("currentSha256", SecuritySecrets.sha256(current))
                .put("manifestId", initial.path("manifestId").asText()).put("recoveryGeneration", initial.path("recoveryGeneration").asText())
                .put("signingKeyId", "test-key");
        String olderNonce = UUID.randomUUID().toString();
        ledger.putArray("usedManifestIds").add(olderNonce).add(initial.path("manifestId").asText());
        ledger.putArray("usedGenerations").add(initial.path("recoveryGeneration").asText());
        Files.write(directory.resolve("current.json"), current);
        Files.write(directory.resolve("ledger.json"), signing.envelope(ledger));
        var snapshot = new TrustedRecovery(properties).snapshot();
        assertThatThrownBy(() -> new TrustedRecovery(properties).current()).isInstanceOf(io.lisops.foundation.http.ApiException.class);
        ObjectNode reusedNonce = manifest().put("manifestId", olderNonce).put("revision", 2);
        assertThatThrownBy(() -> RecoveryHistory.advance(properties, snapshot, reusedNonce)).isInstanceOf(IllegalArgumentException.class);
        ObjectNode reusedGeneration = manifest().put("recoveryGeneration", snapshot.current().generation()).put("revision", 2);
        assertThatThrownBy(() -> RecoveryHistory.advance(properties, snapshot, reusedGeneration)).isInstanceOf(IllegalArgumentException.class);
        ObjectNode fresh = manifest().put("revision", 2);
        assertThat(RecoveryHistory.advance(properties, snapshot, fresh).manifestIds()).hasSize(3);
    }

    /**
     * 验证错配密钥被拒绝，并核对原子替换完整保留超过单次缓冲区的字节。
     *
     * @throws Exception 恢复测试材料的 JSON 编解码、签名或临时文件操作失败
     */
    @Test void wrongSigningKeyIsRejectedAndAtomicReplacementPreservesExactBytes() throws Exception {
        var first = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var second = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path key = directory.resolve("private-key.fixture");
        Files.writeString(key, Base64.getEncoder().encodeToString(first.getPrivate().getEncoded()));
        assertThatThrownBy(() -> new RecoverySigning(key, Base64.getEncoder().encodeToString(second.getPublic().getEncoded())))
                .isInstanceOf(GeneralSecurityException.class);
        byte[] payload = new byte[65537];
        new java.security.SecureRandom().nextBytes(payload);
        Path destination = directory.resolve("atomic.fixture");
        RecoverySigning.replace(destination, payload);
        assertThat(Files.readAllBytes(destination)).isEqualTo(payload);
    }

    /**
     * 构造绑定临时目录与指定公钥的恢复安全配置。
     *
     * @param publicKey 用于构造可信恢复配置的 Ed25519 公钥编码字节
     * @return 绑定指定恢复目录和可信公钥的安全配置
     */
    private BrowserSecurityProperties properties(byte[] publicKey) {
        return new BrowserSecurityProperties(List.of("https://test.invalid"), false, SecuritySecrets.randomToken(), directory,
                Base64.getEncoder().encodeToString(publicKey), "test-key");
    }

    /**
     * 构造五分钟有效、双人复核且证明范围为空的基准清单。
     *
     * @return 五分钟有效、双人复核且证明范围为空的基准恢复清单
     */
    private ObjectNode manifest() {
        ObjectNode manifest = RecoverySigning.JSON.createObjectNode();
        manifest.put("schemaVersion", 1).put("manifestId", UUID.randomUUID().toString())
                .put("recoveryGeneration", SecuritySecrets.randomToken()).put("revision", 1).put("businessOpen", false)
                .put("signingKeyId", "test-key").put("previousManifestSha256", "0".repeat(64))
                .put("backupId", "synthetic-backup").put("backupSha256", "a".repeat(64))
                .put("databaseInstanceId", "synthetic-database").put("epochHighWaterH", 0)
                .put("epochCoverage", "NO_AGENT_IDENTITIES_ISSUED").put("operator", "operator-a").put("reviewer", "reviewer-b")
                .put("createdAt", NOW.toString()).put("expiresAt", NOW.plusSeconds(300).toString());
        manifest.putArray("accounts");
        manifest.putArray("roles");
        manifest.putArray("hostGrants");
        return manifest;
    }
}
