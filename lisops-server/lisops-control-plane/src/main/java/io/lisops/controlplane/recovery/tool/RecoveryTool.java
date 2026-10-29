package io.lisops.controlplane.recovery.tool;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.contracts.EntityId;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lisops.foundation.security.BrowserSecurityProperties;
import io.lisops.foundation.security.SecuritySecrets;
import io.lisops.foundation.security.TrustedRecovery;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/** 提供密钥生成、隔离激活、账户重新证明和中断恢复的命令行入口。 */
public final class RecoveryTool {
    /** 禁止实例化只提供静态规则与类型定义的工具容器。 */
    private RecoveryTool() {}

    /**
     * 分派受控恢复命令；异常只输出固定失败码，避免泄露 JDBC 或解析输入。
     *
     * @param arguments 恢复或夹具模式及目标路径等命令行实参
     */
    public static void main(String[] arguments) {
        try {
            if (arguments.length != 2) throw new IllegalArgumentException("Expected command and manifest path or account identifier");
            switch (arguments[0]) {
                case "keygen" -> generateKey(Path.of(arguments[1]));
                case "activate" -> activate(Path.of(arguments[1]));
                case "reprove-user" -> reprove(EntityId.parse(arguments[1]));
                case "resume" -> resume(UUID.fromString(arguments[1]));
                default -> throw new IllegalArgumentException("Unknown recovery command");
            }
            System.out.println("RECOVERY_OPERATION_COMPLETED");
        } catch (Exception failure) {
            // JDBC 与解析异常可能包含敏感输入，命令行只公开固定失败码。
            System.err.println("RECOVERY_OPERATION_REJECTED");
            System.exit(1);
        }
    }

    /**
     * 生成 Ed25519 密钥对，先限制新私钥文件权限，再写私钥并输出公钥。
     *
     * @param destination 需要原子替换或生成材料的目标绝对路径
     * @throws Exception 生成密钥、限制权限或写入文件失败
     * @throws IllegalArgumentException 目标私钥文件的父目录不存在或不是目录
     */
    private static void generateKey(Path destination) throws Exception {
        Path absolute = destination.toAbsolutePath().normalize();
        if (!Files.isDirectory(absolute.getParent(), LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Key directory must exist");
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Files.createFile(absolute);
        restrictPrivateKey(absolute);
        Files.writeString(absolute, Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()), StandardOpenOption.WRITE);
        System.out.println("LISOPS_RECOVERY_PUBLIC_KEY=" + Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()));
    }

    /**
     * 在 POSIX 或 ACL 文件系统将签名私钥访问权限收紧到所有者。
     *
     * @param privateKey 需要收紧到仅所有者可访问的私钥文件路径
     * @throws Exception 读取文件系统权限能力或收紧 POSIX、ACL 权限失败
     */
    private static void restrictPrivateKey(Path privateKey) throws Exception {
        if (Files.getFileStore(privateKey).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(privateKey, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } else {
            var view = Files.getFileAttributeView(privateKey, java.nio.file.attribute.AclFileAttributeView.class);
            var owner = Files.getOwner(privateKey);
            var access = java.nio.file.attribute.AclEntry.newBuilder().setType(java.nio.file.attribute.AclEntryType.ALLOW)
                    .setPrincipal(owner).setPermissions(java.nio.file.attribute.AclEntryPermission.values()).build();
            view.setAcl(List.of(access));
        }
    }

    /**
     * 持有恢复目录文件锁后读取候选清单，验证当前权威及历史再执行激活。
     *
     * @param candidateFile 候选恢复清单文件路径，必须为有界普通文件
     * @throws Exception 读取清单、验证恢复权威、数据库事务或签名发布失败
     * @throws IllegalArgumentException 候选清单文件不是有界普通文件
     */
    private static void activate(Path candidateFile) throws Exception {
        var properties = properties();
        Path directory = properties.recoveryDirectory();
        Files.createDirectories(directory);
        try (FileChannel lockFile = FileChannel.open(directory.resolve("activation.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = lockFile.lock()) {
            if (!Files.isRegularFile(candidateFile, LinkOption.NOFOLLOW_LINKS) || Files.size(candidateFile) > 1048576) {
                throw new IllegalArgumentException("Recovery manifest file is invalid");
            }
            JsonNode candidate = RecoverySigning.JSON.readTree(Files.readAllBytes(candidateFile));
            var recovery = new TrustedRecovery(properties);
            var previous = previousSnapshot(directory, recovery);
            RecoveryManifest.validate(candidate, previous, Clock.systemUTC());
            requireKey(candidate, properties);
            var history = RecoveryHistory.advance(properties, previous, candidate);
            activateValidated(candidate, previous, properties, history);
        }
    }

    /**
     * 仅在已有权威文档时读取旧快照，缺失一半文档仍由快照校验拒绝。
     *
     * @param directory 存放当前清单、账本或签名测试材料的目标目录
     * @param recovery 提供已验证签名清单与当前代际的恢复权威
     * @return 目录已有权威文件时的完整可信快照；首次激活且两份文件均不存在时为 null
     */
    private static TrustedRecovery.Snapshot previousSnapshot(Path directory, TrustedRecovery recovery) {
        if (Files.exists(directory.resolve("current.json")) || Files.exists(directory.resolve("ledger.json"))) return recovery.snapshot();
        return null;
    }

    /**
     * 按关闸、隔离与高水位修复顺序激活清单；开放时先提交数据库再发布开放文档。
     *
     * @param candidate 待验证或签署发布的候选恢复清单
     * @param previous 上一份可信恢复快照；首次激活时为 null
     * @param properties 可信来源、Cookie 及签名恢复权威配置
     * @param history 已经校验连续性与唯一性的恢复清单和代际历史
     * @throws Exception 数据库恢复处理、事务提交或权威文档发布失败
     * @throws IllegalArgumentException 未先关闭新代际、重复关闭同代际，或开放时变更证明范围
     */
    private static void activateValidated(JsonNode candidate, TrustedRecovery.Snapshot previous,
                                           BrowserSecurityProperties properties, RecoveryHistory.History history) throws Exception {
        boolean open = candidate.path("businessOpen").booleanValue();
        boolean sameGeneration = previous != null && previous.current().generation()
                .equals(RecoveryManifest.text(candidate, "recoveryGeneration"));
        if (previous != null && open && (!sameGeneration || previous.manifest().path("businessOpen").booleanValue())) {
            throw new IllegalArgumentException("Recovery must first activate a closed new generation");
        }
        if (previous != null && !open && sameGeneration) throw new IllegalArgumentException("Isolation requires a fresh recovery generation");
        if (open && previous != null) requireUnchangedScope(candidate, previous.manifest());
        try (var ids = RecoveryDatabase.snowflakeIds(); var connection = RecoveryDatabase.connect()) {
            if (previous == null) RecoveryDatabase.requireEmpty(connection);
            if (open && previous != null) RecoveryDatabase.requireReproved(connection, previous.manifest());
            if (previous == null || !sameGeneration) RecoveryDatabase.isolate(connection, RecoveryManifest.text(candidate, "recoveryGeneration"));
            if (!open || previous == null) RecoveryDatabase.repairEpochFloor(connection,candidate,ids);
            if (open) RecoveryDatabase.requireEpochFloor(connection,candidate);
            // 关闸先发布再提交隔离；开闸先提交数据库再发布，异常中断保持拒绝业务。
            if (!open) writeDocuments(candidate, properties, history);
            connection.commit();
            if (open) writeDocuments(candidate, properties, history);
        }
    }

    /**
     * 从隔离到开放时锁定证明和备份范围，防止借开放操作扩大权限。
     *
     * @param candidate 待验证或签署发布的候选恢复清单
     * @param closed 已经激活且仍关闭业务闸门的恢复清单
     * @throws IllegalArgumentException 待开放清单改变了已隔离清单的证明或备份范围
     */
    private static void requireUnchangedScope(JsonNode candidate, JsonNode closed) {
        for (String field : new String[]{"accounts", "hostGrants", "roles", "backupId", "backupSha256", "databaseInstanceId", "epochHighWaterH", "epochCoverage"}) {
            if (!candidate.path(field).equals(closed.path(field))) throw new IllegalArgumentException("Opening cannot alter the reproved recovery scope");
        }
    }

    /**
     * 签署清单与关联账本，先在待发布目录验证成对文件，再发布并重新核验。
     *
     * @param candidate 待验证或签署发布的候选恢复清单
     * @param properties 可信来源、Cookie 及签名恢复权威配置
     * @param history 已经校验连续性与唯一性的恢复清单和代际历史
     * @throws Exception 签署、写入或重新验证清单与账本失败
     */
    private static void writeDocuments(JsonNode candidate, BrowserSecurityProperties properties, RecoveryHistory.History history) throws Exception {
        var signing = new RecoverySigning(Path.of(environment("LISOPS_RECOVERY_SIGNING_KEY_FILE")), properties.recoveryPublicKey());
        byte[] current = signing.envelope(candidate);
        ObjectNode ledger = RecoverySigning.JSON.createObjectNode();
        ledger.put("schemaVersion", 1).put("revision", candidate.path("revision").longValue())
                .put("currentSha256", SecuritySecrets.sha256(current))
                .put("recoveryGeneration", RecoveryManifest.text(candidate, "recoveryGeneration"))
                .put("manifestId", RecoveryManifest.text(candidate, "manifestId"))
                .put("signingKeyId", properties.recoveryKeyId());
        history.appendTo(ledger);
        byte[] signedLedger = signing.envelope(ledger);
        Path pending = properties.recoveryDirectory().resolve("pending").resolve(RecoveryManifest.text(candidate, "manifestId"));
        Files.createDirectories(pending);
        RecoverySigning.replace(pending.resolve("current.json"), current);
        RecoverySigning.replace(pending.resolve("ledger.json"), signedLedger);
        new TrustedRecovery(atDirectory(properties, pending)).snapshot();
        publishPair(properties.recoveryDirectory(), current, signedLedger);
        new TrustedRecovery(properties).snapshot();
    }

    /**
     * 逐个原子替换清单和账本，成对不一致期间由读取端拒绝业务。
     *
     * @param directory 存放当前清单、账本或签名测试材料的目标目录
     * @param current 已签名的当前恢复清单原始字节
     * @param ledger 已签名账本的完整字节
     * @throws Exception 任一签名权威文件的原子替换失败，读取端须保持拒绝
     */
    private static void publishPair(Path directory, byte[] current, byte[] ledger) throws Exception {
        // 文件只能逐个原子替换；中间不一致时读取端必须拒绝，续接命令负责补齐。
        RecoverySigning.replace(directory.resolve("current.json"), current);
        RecoverySigning.replace(directory.resolve("ledger.json"), ledger);
    }

    /**
     * 只允许续接当前清单已替换而成对发布中断的待发布记录。
     *
     * @param manifestId 需要续接的当前中断激活清单标识
     * @throws Exception 获取恢复锁、读取待发布记录或续接事务失败
     * @throws IllegalArgumentException 待发布清单不属于当前中断的激活记录
     */
    private static void resume(UUID manifestId) throws Exception {
        var properties = properties();
        Path directory = properties.recoveryDirectory();
        try (FileChannel lockFile = FileChannel.open(directory.resolve("activation.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = lockFile.lock()) {
            Path pending = directory.resolve("pending").resolve(manifestId.toString());
            var snapshot = new TrustedRecovery(atDirectory(properties, pending)).snapshot();
            byte[] current = Files.readAllBytes(pending.resolve("current.json"));
            if (!manifestId.toString().equals(RecoveryManifest.text(snapshot.manifest(), "manifestId"))
                    || !java.util.Arrays.equals(current, Files.readAllBytes(directory.resolve("current.json")))) {
                throw new IllegalArgumentException("Only the interrupted current activation may be resumed");
            }
            resumeValidated(properties, pending, snapshot);
        }
    }

    /**
     * 重新确认签名私钥持有权和数据库恢复条件后提交，再完成成对文档发布。
     *
     * @param properties 可信来源、Cookie 及签名恢复权威配置
     * @param pending 已经保留并验证成对签名文件的待发布目录
     * @param snapshot 已经验证签名及清单账本一致性的恢复快照
     * @throws Exception 无法证明私钥持有权、数据库恢复条件不满足或文档发布失败
     */
    private static void resumeValidated(BrowserSecurityProperties properties, Path pending,
                                         TrustedRecovery.Snapshot snapshot) throws Exception {
        // 即使待发布文件已签名，续接操作仍必须证明持有当前签名私钥。
        new RecoverySigning(Path.of(environment("LISOPS_RECOVERY_SIGNING_KEY_FILE")), properties.recoveryPublicKey());
        try (var ids = RecoveryDatabase.snowflakeIds(); var connection = RecoveryDatabase.connect()) {
            if (snapshot.manifest().path("businessOpen").booleanValue()) RecoveryDatabase.requireReproved(connection, snapshot.manifest());
            else {
                RecoveryDatabase.isolate(connection, snapshot.current().generation());
                RecoveryDatabase.repairEpochFloor(connection,snapshot.manifest(),ids);
            }
            RecoveryDatabase.requireEpochFloor(connection,snapshot.manifest());
            connection.commit();
            publishPair(properties.recoveryDirectory(), Files.readAllBytes(pending.resolve("current.json")),
                    Files.readAllBytes(pending.resolve("ledger.json")));
        }
    }

    /**
     * 复制恢复安全配置，仅将读取目录替换为待发布目录。
     *
     * @param properties 可信来源、Cookie 及签名恢复权威配置
     * @param directory 存放当前清单、账本或签名测试材料的目标目录
     * @return 绑定指定恢复目录和可信公钥的安全配置
     */
    private static BrowserSecurityProperties atDirectory(BrowserSecurityProperties properties, Path directory) {
        return new BrowserSecurityProperties(properties.allowedOrigins(), properties.localLoopbackHttp(), properties.serviceToken(),
                directory, properties.recoveryPublicKey(), properties.recoveryKeyId());
    }

    /**
     * 持有恢复文件锁并要求业务关闭，在事务中重新证明指定账户。
     *
     * @param userId 目标用户的唯一标识
     * @throws Exception 获取锁、恢复验证或账户重证事务失败
     * @throws IllegalArgumentException 业务尚未关闭，不允许重新证明账户
     */
    private static void reprove(EntityId userId) throws Exception {
        var properties = properties();
        try (FileChannel lockFile = FileChannel.open(properties.recoveryDirectory().resolve("activation.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = lockFile.lock()) {
            var snapshot = new TrustedRecovery(properties).snapshot();
            if (snapshot.manifest().path("businessOpen").asBoolean(true)) throw new IllegalArgumentException("Recovery reproof requires isolation");
            try (var ids = RecoveryDatabase.snowflakeIds(); var connection = RecoveryDatabase.connect()) {
                RecoveryDatabase.reproveAccount(connection, snapshot.manifest(), userId, ids);
                connection.commit();
            }
        }
    }

    /**
     * 从必需环境输入构造命令行恢复配置，不授予 HTTP 服务身份。
     *
     * @return 绑定指定恢复目录和可信公钥的安全配置
     */
    private static BrowserSecurityProperties properties() {
        return new BrowserSecurityProperties(List.of("https://recovery.invalid"), false,
                "RECOVERY_CLI_HAS_NO_HTTP_SERVICE_IDENTITY", Path.of(environment("LISOPS_RECOVERY_DIRECTORY")).toAbsolutePath().normalize(),
                environment("LISOPS_RECOVERY_PUBLIC_KEY"), environment("LISOPS_RECOVERY_KEY_ID"));
    }

    /**
     * 要求候选清单签名标识与配置的可信密钥标识相同。
     *
     * @param candidate 待验证或签署发布的候选恢复清单
     * @param properties 可信来源、Cookie 及签名恢复权威配置
     * @throws IllegalArgumentException 候选清单的签名密钥标识与配置权威不一致
     */
    private static void requireKey(JsonNode candidate, BrowserSecurityProperties properties) {
        if (!properties.recoveryKeyId().equals(RecoveryManifest.text(candidate, "signingKeyId"))) {
            throw new IllegalArgumentException("Recovery signing key identity mismatch");
        }
    }

    /**
     * 读取必需且非空白的运行时输入，缺失时直接拒绝操作。
     *
     * @param name 必须存在且非空白的环境变量名称
     * @return 指定必需环境变量的原始非空白值
     * @throws IllegalArgumentException 必需环境变量未配置或只包含空白
     */
    static String environment(String name) {
        String configured = System.getenv(name);
        if (configured == null || configured.isBlank()) throw new IllegalArgumentException("Missing required runtime input");
        return configured;
    }
}
