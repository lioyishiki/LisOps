package io.lisops.controlplane.registration;

import io.lisops.foundation.http.ApiException;
import java.util.Base64;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/** 在查询数据库前严格解析注册凭证的规范编码。 */
public final class RegistrationCredentialParser {
    /** 禁止实例化只提供静态规则与类型定义的工具容器。 */
    private RegistrationCredentialParser() {}

    /** 在任何数据库查询前严格校验总长、前缀、规范 UUID 与随机材料编码。 */
    public static Parsed parse(String credential) {
        // 空值、畸形、超长和非规范编码都须在任何数据库查询前拒绝。
        if (credential == null || credential.length() != 132) throw invalid();
        String[] segments = credential.split("\\.", -1);
        if (segments.length != 4 || !"lisreg1".equals(segments[0])
                || !canonicalEntropy(segments[1]) || !canonicalEntropy(segments[3])) throw invalid();
        try {
            UUID id = UUID.fromString(segments[2]);
            if (!id.toString().equals(segments[2])) throw invalid();
            return new Parsed(id, segments[1], segments[3]);
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    /** 要求随机材料为恰好 32 字节的规范无填充 URL 安全 Base64。 */
    private static boolean canonicalEntropy(String encoded) {
        if (!encoded.matches("[A-Za-z0-9_-]{43}")) return false;
        byte[] decoded = Base64.getUrlDecoder().decode(encoded);
        return decoded.length == 32 && Base64.getUrlEncoder().withoutPadding().encodeToString(decoded).equals(encoded);
    }

    /** 返回不回显凭据内容的统一认证拒绝错误。 */
    static ApiException invalid() {
        return new ApiException("REGISTRATION_CREDENTIAL_INVALID", "注册凭证无效或已失效", HttpStatus.UNAUTHORIZED);
    }

    /** 携带已规范解析的注册凭证组成部分，文本输出隐藏随机秘密。 */
    public record Parsed(UUID id, String recoveryGeneration, String secret) {
        /** 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。 */
        @Override public String toString() { return "Parsed[secret=REDACTED]"; }
    }
}
