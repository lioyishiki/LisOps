package io.lisops.foundation.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.InvalidKeyException;

/** 集中生成和比较认证材料，提供摘要寻址及与会话绑定的 CSRF 派生。 */
public final class SecuritySecrets {
    private static final SecureRandom RANDOM = new SecureRandom();
    /** 禁止实例化安全材料工具，统一复用安全随机源。 */
    private SecuritySecrets() {}

    /** 使用安全随机源产生 32 字节熵，并编码为无填充 URL 安全令牌。 */
    public static String randomToken() {
        byte[] entropy = new byte[32];
        RANDOM.nextBytes(entropy);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
    }

    /** 计算 UTF-8 文本或原始字节的 SHA-256 十六进制摘要，供秘密摘要存储和完整性校验。 */
    public static String sha256(String secret) {
        return sha256(secret.getBytes(StandardCharsets.UTF_8));
    }

    /** 计算 UTF-8 文本或原始字节的 SHA-256 十六进制摘要，供秘密摘要存储和完整性校验。 */
    public static String sha256(byte[] content) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /** 对已提供的输入进行摘要库提供的恒定时间字节比较，缺失任一输入即不匹配。 */
    public static boolean equal(String expected, String submitted) {
        return submitted != null && expected != null && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), submitted.getBytes(StandardCharsets.UTF_8));
    }

    /** 以会话令牌为密钥及固定域前缀派生 CSRF 值，绑定当前会话标识。 */
    public static String csrfToken(String token, String sessionId) {
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hmac.doFinal(
                    ("lisops-csrf-v1:" + sessionId).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException impossible) { throw new IllegalStateException(impossible); }
    }
}
