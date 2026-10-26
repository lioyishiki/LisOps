import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** 使用 JDK 密码学能力生成隔离安全夹具，避免验证器额外依赖 Python 加密库。 */
public final class FoundationSecurityFixture {
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();

    /** 夹具生成入口：校验绝对目标路径，按模式生成恢复材料或受限权限的引导文件。 */
    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 2) throw new IllegalArgumentException("fixture mode and destination required");
        Path destination = Path.of(arguments[1]);
        if (!destination.isAbsolute()) throw new IllegalArgumentException("absolute fixture destination required");
        switch (arguments[0]) {
            case "recovery" -> recovery(destination);
            case "bootstrap" -> bootstrap(destination);
            default -> throw new IllegalArgumentException("unsupported fixture mode");
        }
    }

    /** 生成临时 Ed25519 签名恢复材料，并输出校验所需公钥。 */
    private static void recovery(Path directory) throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] entropy = new byte[32];
        new SecureRandom().nextBytes(entropy);
        String metadata = "\"schemaVersion\":1,\"signingKeyId\":\"foundation-fixture\","
                + "\"manifestId\":\"" + UUID.randomUUID() + "\","
                + "\"recoveryGeneration\":\"" + URL_ENCODER.encodeToString(entropy) + "\",\"revision\":1";
        byte[] current = signed("{" + metadata + ",\"businessOpen\":true,\"epochHighWaterH\":0}", keys.getPrivate());
        String currentDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(current));
        byte[] ledger = signed("{" + metadata + ",\"currentSha256\":\"" + currentDigest + "\"}", keys.getPrivate());
        Files.write(directory.resolve("current.json"), current, StandardOpenOption.CREATE_NEW);
        Files.write(directory.resolve("ledger.json"), ledger, StandardOpenOption.CREATE_NEW);
        System.out.println(Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()));
    }

    /** 为夹具负载签名，并封装成 Base64 URL 安全编码的签名信封。 */
    private static byte[] signed(String payload, PrivateKey key) throws Exception {
        byte[] encoded = payload.getBytes(StandardCharsets.UTF_8);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(key);
        signer.update(encoded);
        return ("{\"payload\":\"" + URL_ENCODER.encodeToString(encoded)
                + "\",\"signature\":\"" + URL_ENCODER.encodeToString(signer.sign()) + "\"}")
                .getBytes(StandardCharsets.UTF_8);
    }

    /** 从环境读取夹具密码，在确认文件仅属主可访问后写入引导材料。 */
    private static void bootstrap(Path file) throws Exception {
        String password = System.getenv("LISOPS_FIXTURE_BOOTSTRAP_PASSWORD");
        if (password == null || password.length() < 32) throw new IllegalArgumentException("fixture password required");
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } else {
            Files.createFile(file);
            var access = Files.getFileAttributeView(file, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (access == null) throw new IllegalStateException("verifiable fixture file permissions required");
            var owner = access.getOwner();
            access.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()));
        }
        // 先移除继承的非属主访问权限，再写入秘密，避免短暂暴露明文。
        Files.writeString(file, password, StandardCharsets.UTF_8, StandardOpenOption.WRITE);
    }
}
