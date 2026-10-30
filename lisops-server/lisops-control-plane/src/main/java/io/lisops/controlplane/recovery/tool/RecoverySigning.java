package io.lisops.controlplane.recovery.tool;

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

    /**
     * 读取有界普通私钥文件，构造 Ed25519 私钥并确认与配置公钥配对。
     *
     * @param keyFile 保存 Base64 编码 Ed25519 私钥的有界普通文件
     * @param publicKey 用于验证私钥归属的 Base64 编码 Ed25519 公钥
     * @throws IOException 签名私钥文件无法读取
     * @throws GeneralSecurityException 私钥无法构造或与预期公钥不匹配
     * @throws IllegalArgumentException 私钥不是有界普通文件或编码不合法
     */
    RecoverySigning(Path keyFile, String publicKey) throws IOException, GeneralSecurityException {
        if (!Files.isRegularFile(keyFile, LinkOption.NOFOLLOW_LINKS) || Files.size(keyFile) > 4096) {
            throw new IllegalArgumentException("Recovery signing key file is invalid");
        }
        byte[] encoded = Base64.getDecoder().decode(Files.readString(keyFile).strip());
        privateKey = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(encoded));
        java.util.Arrays.fill(encoded, (byte) 0);
        requireMatchingPublicKey(publicKey);
    }

    /**
     * 签署固定挑战再用预期公钥验证，确认私钥属于指定签名权威。
     *
     * @param encoded 预期 Ed25519 公钥的 Base64 编码
     * @throws GeneralSecurityException 公钥无法解析、签名校验失败或密钥对不匹配
     */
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

    /**
     * 签署清单原始 JSON 字节，将载荷与签名编码为独立信封。
     *
     * @param manifest 当前操作已验证或待签署的恢复清单
     * @return 包含原始 JSON 载荷与 Ed25519 签名的 URL 安全 Base64 信封字节
     * @throws IOException 恢复载荷或签名信封无法序列化
     * @throws GeneralSecurityException Ed25519 签名初始化或签名运算失败
     */
    byte[] envelope(JsonNode manifest) throws IOException, GeneralSecurityException {
        byte[] payload = JSON.writeValueAsBytes(manifest);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(privateKey);
        signer.update(payload);
        return JSON.writeValueAsBytes(Map.of("payload", encode(payload), "signature", encode(signer.sign())));
    }

    /**
     * 先完整写入并刷盘临时文件，再以原子替换发布，最后清理残留临时文件。
     *
     * @param destination 需要原子替换或生成材料的目标绝对路径
     * @param bytes 需要完整写入并原子替换的文件原始字节
     * @throws IOException 临时写入、刷盘、原子替换或临时文件清理失败
     */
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

    /**
     * 在支持的平台刷盘父目录，保证原子替换后的目录项持久化。
     *
     * @param directory 存放当前清单、账本或签名测试材料的目标目录
     * @throws IOException 支持目录刷盘的平台无法打开或持久化目录项
     */
    private static void forceDirectory(Path directory) throws IOException {
        // Windows 不允许把目录作为 FileChannel 打开；文件内容已在原子替换前完成刷盘。
        if (System.getProperty("os.name").startsWith("Windows")) return;
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    /**
     * 使用无填充 URL 安全 Base64 编码签名信封字段。
     *
     * @param bytes 需要进行 Base64 编码的原始盐、摘要或签名字节
     * @return 无填充的 URL 安全 Base64 文本
     */
    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
