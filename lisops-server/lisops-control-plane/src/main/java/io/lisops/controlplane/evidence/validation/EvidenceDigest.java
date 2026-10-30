package io.lisops.controlplane.evidence.validation;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 归档和逐读共享同一个完整字节SHA256合同。 */
public final class EvidenceDigest {
    /** 禁止实例化摘要函数。 */
    private EvidenceDigest() {}

    /**
     * 计算完整不可变字节摘要。
     * @param content 冻结字节
     * @return 小写SHA256
     * @throws IllegalStateException 运行环境无法提供 SHA-256 摘要算法
     */
    public static String sha256(byte[] content) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content)); }
        catch (NoSuchAlgorithmException unavailable) { throw new IllegalStateException("SHA-256 is required",unavailable); }
    }
}
