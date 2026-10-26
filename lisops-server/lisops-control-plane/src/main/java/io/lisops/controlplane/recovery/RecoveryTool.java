package io.lisops.controlplane.recovery;

import com.fasterxml.jackson.databind.JsonNode;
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

public final class RecoveryTool {
    private RecoveryTool() {}

    public static void main(String[] arguments) {
        try {
            if (arguments.length != 2) throw new IllegalArgumentException("Expected command and manifest path or account identifier");
            switch (arguments[0]) {
                case "keygen" -> generateKey(Path.of(arguments[1]));
                case "activate" -> activate(Path.of(arguments[1]));
                case "reprove-user" -> reprove(UUID.fromString(arguments[1]));
                case "resume" -> resume(UUID.fromString(arguments[1]));
                default -> throw new IllegalArgumentException("Unknown recovery command");
            }
            System.out.println("RECOVERY_OPERATION_COMPLETED");
        } catch (Exception failure) {
            // JDBC and parsing exceptions can include sensitive input; this CLI exposes only a fixed failure code.
            System.err.println("RECOVERY_OPERATION_REJECTED");
            System.exit(1);
        }
    }

    private static void generateKey(Path destination) throws Exception {
        Path absolute = destination.toAbsolutePath().normalize();
        if (!Files.isDirectory(absolute.getParent(), LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Key directory must exist");
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Files.createFile(absolute);
        restrictPrivateKey(absolute);
        Files.writeString(absolute, Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()), StandardOpenOption.WRITE);
        System.out.println("LISOPS_RECOVERY_PUBLIC_KEY=" + Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()));
    }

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

    private static TrustedRecovery.Snapshot previousSnapshot(Path directory, TrustedRecovery recovery) {
        if (Files.exists(directory.resolve("current.json")) || Files.exists(directory.resolve("ledger.json"))) return recovery.snapshot();
        return null;
    }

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
        try (var connection = RecoveryDatabase.connect()) {
            if (previous == null) RecoveryDatabase.requireEmpty(connection);
            if (open && previous != null) RecoveryDatabase.requireReproved(connection, previous.manifest());
            if (previous == null || !sameGeneration) RecoveryDatabase.isolate(connection, RecoveryManifest.text(candidate, "recoveryGeneration"));
            if (!open || previous == null) RecoveryDatabase.repairEpochFloor(connection,candidate);
            if (open) RecoveryDatabase.requireEpochFloor(connection,candidate);
            if (!open) writeDocuments(candidate, properties, history);
            connection.commit();
            if (open) writeDocuments(candidate, properties, history);
        }
    }

    private static void requireUnchangedScope(JsonNode candidate, JsonNode closed) {
        for (String field : new String[]{"accounts", "hostGrants", "roles", "backupId", "backupSha256", "databaseInstanceId", "epochHighWaterH", "epochCoverage"}) {
            if (!candidate.path(field).equals(closed.path(field))) throw new IllegalArgumentException("Opening cannot alter the reproved recovery scope");
        }
    }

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

    private static void publishPair(Path directory, byte[] current, byte[] ledger) throws Exception {
        RecoverySigning.replace(directory.resolve("current.json"), current);
        RecoverySigning.replace(directory.resolve("ledger.json"), ledger);
    }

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

    private static void resumeValidated(BrowserSecurityProperties properties, Path pending,
                                         TrustedRecovery.Snapshot snapshot) throws Exception {
        // Possession of the signing key is required even though the retained pair is already signed.
        new RecoverySigning(Path.of(environment("LISOPS_RECOVERY_SIGNING_KEY_FILE")), properties.recoveryPublicKey());
        try (var connection = RecoveryDatabase.connect()) {
            if (snapshot.manifest().path("businessOpen").booleanValue()) RecoveryDatabase.requireReproved(connection, snapshot.manifest());
            else {
                RecoveryDatabase.isolate(connection, snapshot.current().generation());
                RecoveryDatabase.repairEpochFloor(connection,snapshot.manifest());
            }
            RecoveryDatabase.requireEpochFloor(connection,snapshot.manifest());
            connection.commit();
            publishPair(properties.recoveryDirectory(), Files.readAllBytes(pending.resolve("current.json")),
                    Files.readAllBytes(pending.resolve("ledger.json")));
        }
    }

    private static BrowserSecurityProperties atDirectory(BrowserSecurityProperties properties, Path directory) {
        return new BrowserSecurityProperties(properties.allowedOrigins(), properties.localLoopbackHttp(), properties.serviceToken(),
                directory, properties.recoveryPublicKey(), properties.recoveryKeyId());
    }

    private static void reprove(UUID userId) throws Exception {
        var properties = properties();
        try (FileChannel lockFile = FileChannel.open(properties.recoveryDirectory().resolve("activation.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = lockFile.lock()) {
            var snapshot = new TrustedRecovery(properties).snapshot();
            if (snapshot.manifest().path("businessOpen").asBoolean(true)) throw new IllegalArgumentException("Recovery reproof requires isolation");
            try (var connection = RecoveryDatabase.connect()) {
                RecoveryDatabase.reproveAccount(connection, snapshot.manifest(), userId);
                connection.commit();
            }
        }
    }

    private static BrowserSecurityProperties properties() {
        return new BrowserSecurityProperties(List.of("https://recovery.invalid"), false,
                "RECOVERY_CLI_HAS_NO_HTTP_SERVICE_IDENTITY", Path.of(environment("LISOPS_RECOVERY_DIRECTORY")).toAbsolutePath().normalize(),
                environment("LISOPS_RECOVERY_PUBLIC_KEY"), environment("LISOPS_RECOVERY_KEY_ID"));
    }

    private static void requireKey(JsonNode candidate, BrowserSecurityProperties properties) {
        if (!properties.recoveryKeyId().equals(RecoveryManifest.text(candidate, "signingKeyId"))) {
            throw new IllegalArgumentException("Recovery signing key identity mismatch");
        }
    }

    static String environment(String name) {
        String configured = System.getenv(name);
        if (configured == null || configured.isBlank()) throw new IllegalArgumentException("Missing required runtime input");
        return configured;
    }
}
