package io.lisops.controlplane.identity.validation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.springframework.stereotype.Component;

/** 按统一密码策略生成并验证带独立随机盐的 Argon2id 摘要。 */
@Component
public class PasswordHasher {
    private static final String PARAMETERS = "$argon2id$v=19$m=19456,t=2,p=1$";
    private final SecureRandom random = new SecureRandom();

    /**
     * 按码点与 UTF-8 字节数校验密码长度，并拒绝非法代理字符。
     *
     * @param password 待按密码策略校验或验证的密码明文，禁止记录日志
     * @throws IllegalArgumentException 密码为空、码点或字节长度超限，或包含非法代理字符
     */
    public void validate(String password) {
        if (password == null) throw new IllegalArgumentException("密码不符合长度要求");
        int points = password.codePointCount(0, password.length());
        if (points < 12 || points > 128 || password.getBytes(StandardCharsets.UTF_8).length > 512
                || password.codePoints().anyMatch(point -> point >= 0xD800 && point <= 0xDFFF)) {
            throw new IllegalArgumentException("密码不符合长度要求");
        }
    }

    /**
     * 先执行密码策略，再以独立随机盐生成统一参数的 Argon2id 编码。
     *
     * @param password 待按密码策略校验或验证的密码明文，禁止记录日志
     * @return 含固定 Argon2id 参数、独立随机盐与摘要的编码文本
     */
    public String hash(String password) {
        validate(password);
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        return PARAMETERS + encode(salt) + "$" + encode(derive(password, salt));
    }

    /**
     * 仅验证支持的规范参数与长度，损坏编码或错误密码返回失败。
     *
     * @param password 待按密码策略校验或验证的密码明文，禁止记录日志
     * @param encoded 按支持的 Argon2id 参数编码的密码摘要；null 或损坏编码均不匹配
     * @return 支持的摘要格式与实际派生值一致时为 true；空值、损坏编码或错误密码为 false
     */
    public boolean matches(String password, String encoded) {
        if (password == null || password.length() > 256 || encoded == null || !encoded.startsWith(PARAMETERS)) return false;
        String[] parts = encoded.substring(PARAMETERS.length()).split("\\$", -1);
        if (parts.length != 2) return false;
        try {
            byte[] salt = Base64.getDecoder().decode(parts[0]);
            byte[] expected = Base64.getDecoder().decode(parts[1]);
            return salt.length == 16 && expected.length == 32 && MessageDigest.isEqual(expected, derive(password, salt));
        } catch (IllegalArgumentException invalid) { return false; }
    }

    /**
     * 按固定 Argon2id 参数派生摘要，完成后清空临时密码字节。
     *
     * @param password 待按密码策略校验或验证的密码明文，禁止记录日志
     * @param salt 本次密码派生使用的独立随机盐
     * @return 按固定 Argon2id 参数派生的 32 字节密码摘要
     */
    private static byte[] derive(String password, byte[] salt) {
        byte[] passwordBytes = password.getBytes(StandardCharsets.UTF_8);
        try {
            var parameters = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id).withVersion(19)
                    .withMemoryAsKB(19456).withIterations(2).withParallelism(1).withSalt(salt).build();
            var generator = new Argon2BytesGenerator();
            generator.init(parameters);
            byte[] digest = new byte[32];
            generator.generateBytes(passwordBytes, digest);
            return digest;
        } finally { Arrays.fill(passwordBytes, (byte) 0); }
    }
    /**
     * 将盐或摘要编码为无填充标准 Base64，以匹配密码摘要格式。
     *
     * @param bytes 需要进行 Base64 编码的原始盐、摘要或签名字节
     * @return 不带填充的标准 Base64 文本
     */
    private static String encode(byte[] bytes) { return Base64.getEncoder().withoutPadding().encodeToString(bytes); }
}
