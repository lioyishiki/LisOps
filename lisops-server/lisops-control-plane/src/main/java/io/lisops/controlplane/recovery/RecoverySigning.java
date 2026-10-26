package io.lisops.controlplane.recovery;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Map;

/** 使用 Ed25519 签署恢复文档，并以刷盘和原子替换发布文件。 */
final class RecoverySigning {
    static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());
    private final PrivateKey privateKey;

    /** 读取有界普通私钥文件，构造 Ed25519 私钥并确认与配置公钥配对。 */
    RecoverySigning(Path keyFile, String publicKey) throws IOException, GeneralSecurityException {
        if (!Files.isRegularFile(keyFile, LinkOption.NOFOLLOW_LINKS) || Files.size(keyFile) > 4096) {
            throw new IllegalArgumentException("Recovery signing key file is invalid");
        }
        byte[] encoded = Base64.getDecoder().decode(Files.readString(keyFile).strip());
        privateKey = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(encoded));
        java.util.Arrays.fill(encoded, (byte) 0);
        requireMatchingPublicKey(publicKey);
    }

    /** 签署固定挑战再用预期公钥验证，确认私钥属于指定签名权威。 */
    private void requireMatchingPublicKey(String encoded) throws GeneralSecurityException {
        PublicKey expected = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(encoded)));
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(privateKey);
        signer.update(new byte[]{1});
        byte[] proof = signer.sign();
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(expected);
        verifier.update(new byte[]{1});
        if (!verifier.verify(proof)) throw new GeneralSecurityException("Recovery key pair does not match");
    }

    /** 签署清单原始 JSON 字节，将载荷与签名编码为独立信封。 */
    byte[] envelope(JsonNode manifest) throws IOException, GeneralSecurityException {
        byte[] payload = JSON.writeValueAsBytes(manifest);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(privateKey);
        signer.update(payload);
        return JSON.writeValueAsBytes(Map.of("payload", encode(payload), "signature", encode(signer.sign())));
    }

    /** 先完整写入并刷盘临时文件，再以原子替换发布，最后清理残留临时文件。 */
    static void replace(Path destination, byte[] bytes) throws IOException {
        Path pending = Files.createTempFile(destination.getParent(), ".recovery-", ".pending");
        try {
            try (FileChannel channel = FileChannel.open(pending, StandardOpenOption.WRITE)) {
                ByteBuffer pendingBytes = ByteBuffer.wrap(bytes);
                while (pendingBytes.hasRemaining()) channel.write(pendingBytes);
                channel.force(true);
            }
            Files.move(pending, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectory(destination.getParent());
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    /** 在支持的平台刷盘父目录，保证原子替换后的目录项持久化。 */
    private static void forceDirectory(Path directory) throws IOException {
        // Windows 不允许把目录作为 FileChannel 打开；文件内容已在原子替换前完成刷盘。
        if (System.getProperty("os.name").startsWith("Windows")) return;
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    /** 使用无填充 URL 安全 Base64 编码签名信封字段。 */
    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
