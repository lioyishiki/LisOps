package io.lisops.foundation.security;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.ApiException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnExpression("'${lisops.role}' == 'control-plane' or '${lisops.role}' == 'api-gateway'")
public class TrustedRecovery {
    private final BrowserSecurityProperties properties;
    private final PublicKey publicKey;
    private final ObjectMapper json = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());

    public TrustedRecovery(BrowserSecurityProperties properties) {
        this.properties = properties;
        try {
            publicKey = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(
                    Base64.getDecoder().decode(properties.recoveryPublicKey())));
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new IllegalArgumentException("trusted recovery public key invalid");
        }
    }

    public record Current(String generation, long revision) {}
    public record Snapshot(Current current, JsonNode manifest, String currentSha256) {}

    public Current current() {
        Snapshot snapshot = snapshot();
        if (!snapshot.manifest().path("businessOpen").booleanValue()) throw unavailable();
        return snapshot.current();
    }

    public Snapshot snapshot() {
        try { return verifiedCurrent(); }
        catch (IOException | GeneralSecurityException | IllegalArgumentException invalid) { throw unavailable(); }
    }

    private Snapshot verifiedCurrent() throws IOException, GeneralSecurityException {
        byte[] currentBytes = read("current.json");
        JsonNode current = verifiedPayload(currentBytes);
        JsonNode ledger = verifiedPayload(read("ledger.json"));
        String generation = requiredText(current, "recoveryGeneration");
        long revision = current.path("revision").asLong(-1);
        UUID.fromString(requiredText(current, "manifestId"));
        byte[] generationBytes = Base64.getUrlDecoder().decode(generation);
        if (generationBytes.length != 32 || !generation.equals(Base64.getUrlEncoder().withoutPadding().encodeToString(generationBytes)) || revision < 1
                || revision != ledger.path("revision").asLong(-1)
                || !generation.equals(requiredText(ledger, "recoveryGeneration"))
                || !requiredText(current, "manifestId").equals(requiredText(ledger, "manifestId"))
                || !SecuritySecrets.equal(SecuritySecrets.sha256(currentBytes), requiredText(ledger, "currentSha256"))
                || !current.path("businessOpen").isBoolean()) throw unavailable();
        return new Snapshot(new Current(generation, revision), current, SecuritySecrets.sha256(currentBytes));
    }

    private JsonNode verifiedPayload(byte[] envelopeBytes) throws IOException, GeneralSecurityException {
        JsonNode envelope = json.readTree(envelopeBytes);
        byte[] payload = Base64.getUrlDecoder().decode(requiredText(envelope, "payload"));
        byte[] signature = Base64.getUrlDecoder().decode(requiredText(envelope, "signature"));
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(publicKey);
        verifier.update(payload);
        if (!verifier.verify(signature)) throw unavailable();
        JsonNode decoded = json.readTree(payload);
        if (decoded.path("schemaVersion").asInt(-1) != 1
                || !properties.recoveryKeyId().equals(requiredText(decoded, "signingKeyId"))) throw unavailable();
        return decoded;
    }

    private byte[] read(String filename) throws IOException {
        Path file = properties.recoveryDirectory().resolve(filename);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 1048576) throw unavailable();
        return Files.readAllBytes(file);
    }

    private static String requiredText(JsonNode document, String key) {
        JsonNode field = document.get(key);
        if (field == null || !field.isTextual() || field.textValue().isBlank()) throw unavailable();
        return field.textValue();
    }

    private static ApiException unavailable() {
        return new ApiException("RECOVERY_ISOLATED", "受权业务当前处于隔离状态", HttpStatus.SERVICE_UNAVAILABLE);
    }
}
