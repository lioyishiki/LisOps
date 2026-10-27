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

    /**
     * 使用安全随机源产生 32 字节熵，并编码为无填充 URL 安全令牌。
     *
     * @return 32 字节安全随机熵的 URL 安全无填充编码，长度为 43 字符
     */
    public static String randomToken() {
        byte[] entropy = new byte[32];
        RANDOM.nextBytes(entropy);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
    }

    /**
     * 计算 UTF-8 文本或原始字节的 SHA-256 十六进制摘要，供秘密摘要存储和完整性校验。
     *
     * @param secret 用于摘要寻址或完整性校验的 UTF-8 文本
     * @return SHA-256 摘要的 64 位小写十六进制文本
     * @throws IllegalStateException 运行环境缺少必须提供的 SHA-256 算法
     */
    public static String sha256(String secret) {
        return sha256(secret.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 计算 UTF-8 文本或原始字节的 SHA-256 十六进制摘要，供秘密摘要存储和完整性校验。
     *
     * @param content 参与 SHA-256 运算的原始字节，不执行额外文本编码
     * @return SHA-256 摘要的 64 位小写十六进制文本
     * @throws IllegalStateException 运行环境缺少必须提供的 SHA-256 算法
     */
    public static String sha256(byte[] content) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /**
     * 对已提供的输入进行摘要库提供的恒定时间字节比较，缺失任一输入即不匹配。
     *
     * @param expected 平台保存的预期比较值，null 时必须视为不匹配
     * @param submitted 待比较的外部提交值，null 必须视为不匹配
     * @return 两个输入都存在且 UTF-8 字节匹配时为 true，任一为 null 则为 false
     */
    public static boolean equal(String expected, String submitted) {
        return submitted != null && expected != null && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), submitted.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 以会话令牌为密钥及固定域前缀派生 CSRF 值，绑定当前会话标识。
     *
     * @param token 客户端会话或预登录令牌，禁止记录；缺失是否允许由入口语义决定
     * @param sessionId 用于标识当前会话并参与 CSRF 派生的唯一值
     * @return 对固定域前缀及 sessionId 执行 HMAC-SHA256 后的 URL 安全无填充编码
     * @throws IllegalStateException 运行环境不支持 HmacSHA256 或无法初始化给定密钥
     */
    public static String csrfToken(String token, String sessionId) {
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hmac.doFinal(
                    ("lisops-csrf-v1:" + sessionId).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException impossible) { throw new IllegalStateException(impossible); }
    }
}
