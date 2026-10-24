package io.lisops.foundation.security;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.ApiException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TrustedRecoveryTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    @Test void matchingExternalSignatureAndHighWaterAreRequiredForEveryRead() throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String generation = SecuritySecrets.randomToken();
        writeSnapshot(keys, generation, 8, true);
        var reader = reader(keys);
        assertEquals(new TrustedRecovery.Current(generation, 8), reader.current());
        Files.writeString(directory.resolve("current.json"), "{}");
        assertEquals("RECOVERY_ISOLATED", assertThrows(ApiException.class, reader::current).code());
    }

    @Test void closedGateCannotAuthorizeBusinessAndOlderCurrentCannotMatchNewLedger() throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        writeSnapshot(keys, SecuritySecrets.randomToken(), 2, false);
        var reader = reader(keys);
        assertEquals(2, reader.snapshot().current().revision());
        assertThrows(ApiException.class, reader::current);
        byte[] older = Files.readAllBytes(directory.resolve("current.json"));
        writeSnapshot(keys, SecuritySecrets.randomToken(), 3, true);
        Files.write(directory.resolve("current.json"), older);
        assertThrows(ApiException.class, reader::current);
    }

    @Test void missingLedgerOrNonCanonicalGenerationFailsClosed() throws Exception {
        KeyPair keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        writeSnapshot(keys, "A".repeat(42) + "B", 1, true);
        assertThrows(ApiException.class, () -> reader(keys).current());
        writeSnapshot(keys, SecuritySecrets.randomToken(), 1, true);
        Files.delete(directory.resolve("ledger.json"));
        assertThrows(ApiException.class, () -> reader(keys).current());
    }

    private TrustedRecovery reader(KeyPair keys) {
        return new TrustedRecovery(new BrowserSecurityProperties(List.of("https://console.example.test"), false,
                "x".repeat(32), directory, Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()), "test-key"));
    }
    private void writeSnapshot(KeyPair keys, String generation, long revision, boolean open) throws Exception {
        String manifestId = UUID.randomUUID().toString();
        var manifest = new LinkedHashMap<String, Object>();
        manifest.put("schemaVersion", 1); manifest.put("manifestId", manifestId); manifest.put("recoveryGeneration", generation);
        manifest.put("revision", revision); manifest.put("businessOpen", open); manifest.put("signingKeyId", "test-key");
        byte[] current = signed(keys, manifest);
        Files.write(directory.resolve("current.json"), current);
        Files.write(directory.resolve("ledger.json"), signed(keys, Map.of("schemaVersion", 1, "manifestId", manifestId,
                "recoveryGeneration", generation, "revision", revision, "currentSha256", SecuritySecrets.sha256(current), "signingKeyId", "test-key")));
    }
    private byte[] signed(KeyPair keys, Map<String, Object> payload) throws Exception {
        byte[] bytes = json.writeValueAsBytes(payload);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(keys.getPrivate()); signer.update(bytes);
        return json.writeValueAsBytes(Map.of("payload", Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
                "signature", Base64.getUrlEncoder().withoutPadding().encodeToString(signer.sign())));
    }
}
