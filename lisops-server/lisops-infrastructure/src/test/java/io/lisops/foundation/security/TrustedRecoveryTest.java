package io.lisops.foundation.security;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.ApiException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 验证外部签名记录、独立账本和业务开闸状态都必须在每次授权读取时可信。 */
class TrustedRecoveryTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    /**
     * 验证合法签名快照可读，当前文件被替换后下一次读取立即拒绝。
     *
     * @throws Exception 生成密钥、执行签名或临时恢复文件读写失败
     */
    @Test void matchingExternalSignatureAndHighWaterAreRequiredForEveryRead() throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String generation = SecuritySecrets.randomToken();
        writeSnapshot(keys, generation, 8, true);
        var reader = reader(keys);
        assertEquals(new TrustedRecovery.Current(generation, 8), reader.current());
        Files.writeString(directory.resolve("current.json"), "{}");
        assertEquals("RECOVERY_ISOLATED", assertThrows(ApiException.class, reader::current).code());
    }

    /**
     * 验证闭闸允许读取快照但不能授权，旧当前文件也不能匹配新账本。
     *
     * @throws Exception 生成密钥、执行签名或临时恢复文件读写失败
     */
    @Test void closedGateCannotAuthorizeBusinessAndOlderCurrentCannotMatchNewLedger() throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        writeSnapshot(keys, SecuritySecrets.randomToken(), 2, false);
        var reader = reader(keys);
        assertEquals(2, reader.snapshot().current().revision());
        assertThrows(ApiException.class, reader::current);
        byte[] older = Files.readAllBytes(directory.resolve("current.json"));
        writeSnapshot(keys, SecuritySecrets.randomToken(), 3, true);
        Files.write(directory.resolve("current.json"), older);
        assertThrows(ApiException.class, reader::current);
    }

    /**
     * 验证缺少账本或非规范世代编码均保持业务隔离。
     *
     * @throws Exception 生成密钥、执行签名或临时恢复文件读写失败
     */
    @Test void missingLedgerOrNonCanonicalGenerationFailsClosed() throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        writeSnapshot(keys, "A".repeat(42) + "B", 1, true);
        assertThrows(ApiException.class, () -> reader(keys).current());
        writeSnapshot(keys, SecuritySecrets.randomToken(), 1, true);
        Files.delete(directory.resolve("ledger.json"));
        assertThrows(ApiException.class, () -> reader(keys).current());
    }

    /**
     * 使用本例公钥和临时目录创建真实签名校验器。
     *
     * @param keys 本例专用的 Ed25519 签名和验证密钥对
     * @return 使用本例公钥及临时清单目录的真实恢复签名校验器
     */
    private TrustedRecovery reader(KeyPair keys) {
        return new TrustedRecovery(new BrowserSecurityProperties(List.of("https://console.example.test"), false,
                "x".repeat(32), directory, Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()), "test-key"));
    }
    /**
     * 写入相互匹配并独立签名的当前清单和摘要账本。
     *
     * @param keys 本例专用的 Ed25519 签名和验证密钥对
     * @param generation 当前可信恢复世代的规范 URL 安全编码
     * @param revision 文档修订号或可信恢复账本修订序号
     * @param open 本例恢复清单是否允许受权业务开闸
     * @throws Exception 生成密钥、执行签名或临时恢复文件读写失败
     */
    private void writeSnapshot(KeyPair keys, String generation, long revision, boolean open) throws Exception {
        String manifestId = UUID.randomUUID().toString();
        var manifest = new LinkedHashMap<String, Object>();
        manifest.put("schemaVersion", 1); manifest.put("manifestId", manifestId); manifest.put("recoveryGeneration", generation);
        manifest.put("revision", revision); manifest.put("businessOpen", open); manifest.put("signingKeyId", "test-key");
        byte[] current = signed(keys, manifest);
        Files.write(directory.resolve("current.json"), current);
        Files.write(directory.resolve("ledger.json"), signed(keys, Map.of("schemaVersion", 1, "manifestId", manifestId,
                "recoveryGeneration", generation, "revision", revision, "currentSha256", SecuritySecrets.sha256(current), "signingKeyId", "test-key")));
    }
    /**
     * 对指定载荷执行真实 Ed25519 签名并构造编码信封。
     *
     * @param keys 本例专用的 Ed25519 签名和验证密钥对
     * @param payload 将编码为受保护字节并执行真实签名的恢复记录
     * @return 包含 Base64 URL 编码载荷及真实 Ed25519 签名的 JSON 信封字节
     * @throws Exception 生成密钥、执行签名或临时恢复文件读写失败
     */
    private byte[] signed(KeyPair keys, Map<String, Object> payload) throws Exception {
        byte[] bytes = json.writeValueAsBytes(payload);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(keys.getPrivate()); signer.update(bytes);
        return json.writeValueAsBytes(Map.of("payload", Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
                "signature", Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign())));
    }
}
